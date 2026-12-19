package git.artdeell.artvk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import it.unimi.dsi.fastutil.bytes.ByteList;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSubpassDependency;
import org.lwjgl.vulkan.VkSubpassDescription;

@Environment(EnvType.CLIENT)
public class Vk11RenderPassCache implements Destroyable {
	private final Vk11Device device;
	private final Object2ReferenceOpenHashMap<RenderPassLayout, Object2LongMap<AttachmentKey>> renderPassCache = new Object2ReferenceOpenHashMap<>();

	public Vk11RenderPassCache(final Vk11Device device) {
		this.device = device;
	}

	public long getRenderPass(final RenderPassLayout layout) {
		return this.getRenderPass(layout, new AttachmentKey(0L, 0L, 0L));
	}

	public long getRenderPass(final RenderPassLayout layout, final List<RenderPassDescriptor.Attachment> attachments) {
		long clearMask = 0L;
		long loadMask = 0L;
		long storeMask = 0L;
		for (int i = 0; i < attachments.size(); i++) {
			RenderPassDescriptor.Attachment attachment = attachments.get(i);
			if (attachment.clearValue() != null) {
				clearMask |= 1L << i;
			} else if (attachment.load()) {
				loadMask |= 1L << i;
			}
			if (attachment.store()) {
				storeMask |= 1L << i;
			}
		}
		return this.getRenderPass(layout, new AttachmentKey(clearMask, loadMask, storeMask));
	}

	private synchronized long getRenderPass(final RenderPassLayout layout, final AttachmentKey key) {
		Object2LongMap<AttachmentKey> permutations = this.renderPassCache.computeIfAbsent(layout, ignored -> new Object2LongOpenHashMap<>());
		long cached = permutations.getLong(key);
		if (cached != 0L) {
			return cached;
		}

		long renderPass = this.createRenderPass(layout, key);
		permutations.put(key, renderPass);
		return renderPass;
	}

	private long createRenderPass(final RenderPassLayout layout, final AttachmentKey key) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			List<com.mojang.renderpearl.api.GpuFormat> formats = layout.attachmentFormats();
			int attachmentCount = formats.size();
			VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(attachmentCount, stack);
			int[] firstSubpassUsingAttachment = new int[attachmentCount];
			int[] lastSubpassUsingAttachment = new int[attachmentCount];
			Arrays.fill(firstSubpassUsingAttachment, 64);
			Arrays.fill(lastSubpassUsingAttachment, -1);

			for (int i = 0; i < attachmentCount; i++) {
				boolean clear = ((key.clearMask() >>> i) & 1L) != 0L;
				boolean load = ((key.loadMask() >>> i) & 1L) != 0L;
				int loadOp;
				if (clear) {
					loadOp = VK10.VK_ATTACHMENT_LOAD_OP_CLEAR;
				} else if (load) {
					loadOp = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
				} else {
					loadOp = VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE;
				}
				int storeOp = ((key.storeMask() >>> i) & 1L) != 0L ? VK10.VK_ATTACHMENT_STORE_OP_STORE : VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE;
				if (loadOp != VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE) {
					firstSubpassUsingAttachment[i] = -1;
				}
				if (storeOp != VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE) {
					lastSubpassUsingAttachment[i] = 64;
				}
				VkAttachmentDescription att = attachments.get(i);
				att.format(Vk11Const.toVk(formats.get(i)));
				att.samples(VK10.VK_SAMPLE_COUNT_1_BIT);
				att.loadOp(loadOp);
				att.storeOp(storeOp);
				att.stencilLoadOp(loadOp);
				att.stencilStoreOp(storeOp);
				att.initialLayout(loadOp != VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE ? VK10.VK_IMAGE_LAYOUT_GENERAL : VK10.VK_IMAGE_LAYOUT_UNDEFINED);
				att.finalLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			}

			List<RenderPassLayout.Subpass> subpasses = layout.subpasses();
			VkSubpassDescription.Buffer vkSubpasses = VkSubpassDescription.calloc(subpasses.size(), stack);
			long[] usedMasks = new long[subpasses.size()];

			for (int i = 0; i < subpasses.size(); i++) {
				RenderPassLayout.Subpass subpass = subpasses.get(i);
				VkSubpassDescription desc = vkSubpasses.get(i);
				desc.pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS);

				ByteList inputs = subpass.inputAttachments();
				if (!inputs.isEmpty()) {
					VkAttachmentReference.Buffer inputRefs = VkAttachmentReference.calloc(inputs.size(), stack);
					for (int j = 0; j < inputs.size(); j++) {
						int idx = inputs.getByte(j);
						VkAttachmentReference ref = inputRefs.get(j);
						ref.attachment(idx);
						ref.layout(VK10.VK_IMAGE_LAYOUT_GENERAL);
						if (idx != RenderPassLayout.ATTACHMENT_UNUSED) {
							markAttachmentUsed(idx, i, usedMasks, firstSubpassUsingAttachment, lastSubpassUsingAttachment);
						}
					}
					VkSubpassDescription.ninputAttachmentCount(desc.address(), inputs.size());
					desc.pInputAttachments(inputRefs);
				}

				ByteList colors = subpass.colorAttachments();
				if (!colors.isEmpty()) {
					VkAttachmentReference.Buffer colorRefs = VkAttachmentReference.calloc(colors.size(), stack);
					for (int j = 0; j < colors.size(); j++) {
						int idx = colors.getByte(j);
						VkAttachmentReference ref = colorRefs.get(j);
						ref.attachment(idx);
						ref.layout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
						if (idx != RenderPassLayout.ATTACHMENT_UNUSED) {
							markAttachmentUsed(idx, i, usedMasks, firstSubpassUsingAttachment, lastSubpassUsingAttachment);
						}
					}
					desc.colorAttachmentCount(colors.size());
					desc.pColorAttachments(colorRefs);
				}

				int depthIdx = subpass.depthStencilAttachment();
				if (depthIdx != RenderPassLayout.ATTACHMENT_UNUSED) {
					VkAttachmentReference depthRef = VkAttachmentReference.calloc(stack);
					depthRef.attachment(depthIdx);
					depthRef.layout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
					desc.pDepthStencilAttachment(depthRef);
					markAttachmentUsed(depthIdx, i, usedMasks, firstSubpassUsingAttachment, lastSubpassUsingAttachment);
				}
			}

			for (int i = 0; i < subpasses.size(); i++) {
				long preserveMask = 0L;
				long usedMask = usedMasks[i];
				for (int attachment = 0; attachment < attachmentCount; attachment++) {
					if (firstSubpassUsingAttachment[attachment] <= i
						&& lastSubpassUsingAttachment[attachment] >= i
						&& ((usedMask >>> attachment) & 1L) == 0L) {
						preserveMask |= 1L << attachment;
					}
				}
				int preserveCount = Long.bitCount(preserveMask);
				if (preserveCount > 0) {
					IntBuffer preserve = stack.callocInt(preserveCount);
					int out = 0;
					for (int bit = 0; bit < attachmentCount; bit++) {
						if (((preserveMask >>> bit) & 1L) != 0) {
							preserve.put(out++, bit);
						}
					}
					preserve.flip();
					VkSubpassDescription desc = vkSubpasses.get(i);
					VkSubpassDescription.npreserveAttachmentCount(desc.address(), preserveCount);
					desc.pPreserveAttachments(preserve);
				}
			}

			VkSubpassDependency.Buffer dependencies = VkSubpassDependency.calloc(Math.max(1, subpasses.size()), stack);
			for (int i = 0; i < subpasses.size(); i++) {
				VkSubpassDependency dependency = dependencies.get(i);
				dependency.srcSubpass(i == 0 ? VK10.VK_SUBPASS_EXTERNAL : i - 1);
				dependency.dstSubpass(i);
				dependency.srcStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
				dependency.dstStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
				dependency.srcAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
				dependency.dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
			}

			VkRenderPassCreateInfo renderPassInfo = VkRenderPassCreateInfo.calloc(stack)
				.sType$Default()
				.pAttachments(attachments)
				.pSubpasses(vkSubpasses)
				.pDependencies(dependencies);
			VkRenderPassCreateInfo.nattachmentCount(renderPassInfo.address(), attachmentCount);
			VkRenderPassCreateInfo.nsubpassCount(renderPassInfo.address(), subpasses.size());
			VkRenderPassCreateInfo.ndependencyCount(renderPassInfo.address(), subpasses.size());

			LongBuffer pointer = stack.callocLong(1);
			Vk11Utils.crashIfFailure(VK10.vkCreateRenderPass(device.vkDevice(), renderPassInfo, null, pointer), "Failed to create VkRenderPass");
			return pointer.get(0);
		}
	}

	private static void markAttachmentUsed(
		final int attachmentIndex,
		final int subpassIndex,
		final long[] usedMasks,
		final int[] firstSubpassUsingAttachment,
		final int[] lastSubpassUsingAttachment
	) {
		usedMasks[subpassIndex] |= 1L << attachmentIndex;
		firstSubpassUsingAttachment[attachmentIndex] = Math.min(firstSubpassUsingAttachment[attachmentIndex], subpassIndex);
		lastSubpassUsingAttachment[attachmentIndex] = Math.max(lastSubpassUsingAttachment[attachmentIndex], subpassIndex);
	}

	private void invalidateRenderPasses() {
		for (Object2LongMap<AttachmentKey> permutations : this.renderPassCache.values()) {
			for (it.unimi.dsi.fastutil.longs.LongIterator iterator = permutations.values().longIterator(); iterator.hasNext();) {
				long renderPass = iterator.nextLong();
				VK10.vkDestroyRenderPass(device.vkDevice(), renderPass, null);
			}
		}
		this.renderPassCache.clear();
	}

	@Override
	public void destroy() {
		this.invalidateRenderPasses();
	}

	private record AttachmentKey(long clearMask, long loadMask, long storeMask) {
	}
}

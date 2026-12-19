package git.artdeell.artvk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMultiDraw;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;
import org.lwjgl.vulkan.VkDrawIndirectCommand;
import org.lwjgl.vulkan.VkMultiDrawIndexedInfoEXT;
import org.lwjgl.vulkan.VkMultiDrawInfoEXT;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;

@Environment(EnvType.CLIENT)
public class Vk11RenderPass implements RenderPassBackend {
	private final Vk11Device device;
	private final Vk11CommandEncoder encoder;
	private final RenderPass.@Nullable RenderArea renderArea;
	private final int outputWidth;
	private final int outputHeight;
	private final Supplier<String> label;
	protected int pushedDebugGroups = 0;
	private final VkCommandBuffer commandBuffer;
	protected @Nullable Vk11RenderPipeline pipeline;
	private boolean anyDescriptorDirty = false;
	protected Object[] uniforms = new Object[0];

	public Vk11RenderPass(
		final Vk11Device device,
		final Vk11CommandEncoder encoder,
		final VkCommandBuffer commandBuffer,
		final RenderPass.@Nullable RenderArea renderArea,
		final int outputWidth,
		final int outputHeight,
		final Supplier<String> label
	) {
		this.device = device;
		this.encoder = encoder;
		this.commandBuffer = commandBuffer;
		this.renderArea = renderArea;
		this.outputWidth = outputWidth;
		this.outputHeight = outputHeight;
		this.label = label;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
			viewport.x(0.0F);
			viewport.y(0.0F);
			viewport.width(outputWidth);
			viewport.height(outputHeight);
			viewport.minDepth(0.0F);
			viewport.maxDepth(1.0F);
			VK10.vkCmdSetViewport(commandBuffer(), 0, viewport);
			if (renderArea != null) {
				setScissor(stack, commandBuffer(), renderArea.x(), renderArea.y(), renderArea.width(), renderArea.height());
			} else {
				setScissor(stack, commandBuffer(), 0, 0, outputWidth, outputHeight);
			}
		}
	}

	private VkCommandBuffer commandBuffer() {
		return commandBuffer;
	}

	@Override
	public void nextSubpass() {
		VK10.vkCmdNextSubpass(commandBuffer(), VK10.VK_SUBPASS_CONTENTS_INLINE);
	}

	@Override
	public void pushDebugGroup(final @NotNull Supplier<String> label) {
		pushedDebugGroups++;
		device.instance().debug().beginDebugGroup(commandBuffer(), label);
	}

	@Override
	public void popDebugGroup() {
		if (pushedDebugGroups == 0) {
			throw new IllegalStateException("Can't pop more debug groups than was pushed!");
		}

		pushedDebugGroups--;
		device.instance().debug().endDebugGroup(commandBuffer());
	}

	@Override
	public void setPipeline(final @NotNull BackendRenderPipeline backendPipeline) {
		if (!(backendPipeline instanceof Vk11RenderPipeline newPipeline)) {
			throw new IllegalArgumentException("Expected a Vk11RenderPipeline");
		}
		if (!newPipeline.isValid()) {
			throw new IllegalStateException("Pipeline is not valid (may contain invalid shaders?)");
		}
		if (this.pipeline == newPipeline) {
			return;
		}

		this.pipeline = newPipeline;
		this.anyDescriptorDirty = true;
		this.uniforms = new Object[newPipeline.maxUniformBinding + 1];
		VK10.vkCmdBindPipeline(commandBuffer(), VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, newPipeline.pipeline);
	}

	@Override
	public void setUniform(final int index, final @Nullable Object value) {
		if (index < 0) {
			throw new IllegalArgumentException("Negative uniform index");
		}
		if (index < this.uniforms.length && Objects.equals(this.uniforms[index], value)) {
			return;
		}
		if (this.uniforms.length <= index) {
			this.uniforms = Arrays.copyOf(this.uniforms, index + 1);
		}
		this.uniforms[index] = value;
		this.anyDescriptorDirty = true;
	}

	@Override
	public void pushConstants(final ByteBuffer data) {
		if (this.pipeline == null) {
			throw new IllegalStateException("Must bind pipeline before pushing constants");
		}
		VK10.vkCmdPushConstants(commandBuffer(), this.pipeline.pipelineLayout, VK10.VK_SHADER_STAGE_ALL, 0, data);
	}

	@Override
	public void setViewport(final int x, final int y, final int width, final int height) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
			viewport.x(x);
			viewport.y(y);
			viewport.width(width);
			viewport.height(height);
			viewport.minDepth(0.0F);
			viewport.maxDepth(1.0F);
			VK10.vkCmdSetViewport(commandBuffer(), 0, viewport);
		}
	}

	@Override
	public void enableScissor(final int x, final int y, final int width, final int height) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			setScissor(stack, commandBuffer(), x, y, width, height);
		}
	}

	private static void setScissor(final MemoryStack stack, final VkCommandBuffer commandBuffer, final int x, final int y, final int width, final int height) {
		VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
		scissor.offset().set(x, y);
		scissor.extent().set(width, height);
		VK10.vkCmdSetScissor(commandBuffer, 0, scissor);
	}

	@Override
	public void disableScissor() {
		if (renderArea != null) {
			enableScissor(renderArea.x(), renderArea.y(), renderArea.width(), renderArea.height());
		} else {
			enableScissor(0, 0, outputWidth, outputHeight);
		}
	}

	@Override
	public void setVertexBuffer(final int slot, final @Nullable GpuBufferSlice vertexBuffer) {
		if (vertexBuffer == null) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long buffer = ((Vk11GpuBuffer)vertexBuffer.buffer()).vkBuffer();
			long offset = vertexBuffer.offset();
			VK10.vkCmdBindVertexBuffers(commandBuffer(), slot, stack.longs(buffer), stack.longs(offset));
		}
	}

	@Override
	public void setIndexBuffer(final @NotNull GpuBuffer indexBuffer, final IndexType indexType) {
		int type = switch (indexType) {
			case SHORT -> VK10.VK_INDEX_TYPE_UINT16;
			case INT -> VK10.VK_INDEX_TYPE_UINT32;
		};
		VK10.vkCmdBindIndexBuffer(commandBuffer(), ((Vk11GpuBuffer)indexBuffer).vkBuffer(), 0L, type);
	}

	@Override
	public void drawIndexed(final int indexCount, final int instanceCount, final int firstIndex, final int vertexOffset, final int firstInstance) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			VK10.vkCmdDrawIndexed(commandBuffer(), indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	@Override
	public void multiDrawIndexed(final @NotNull IntBuffer drawParameters, final int instanceCount, final int firstInstance, final int drawCount) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			if (device.features.multiDraw()) {
				EXTMultiDraw.nvkCmdDrawMultiIndexedEXT(
					commandBuffer(), drawCount, MemoryUtil.memAddress(drawParameters), instanceCount, firstInstance, VkMultiDrawIndexedInfoEXT.SIZEOF, 0L
				);
			} else {
				long baseAddress = MemoryUtil.memAddress(drawParameters);
				for (int i = 0; i < drawCount; i++) {
					long commandAddress = baseAddress + (long)i * VkMultiDrawIndexedInfoEXT.SIZEOF;
					int firstIndex = MemoryUtil.memGetInt(commandAddress + VkMultiDrawIndexedInfoEXT.FIRSTINDEX);
					int indexCount = MemoryUtil.memGetInt(commandAddress + VkMultiDrawIndexedInfoEXT.INDEXCOUNT);
					int vertexOffset = MemoryUtil.memGetInt(commandAddress + VkMultiDrawIndexedInfoEXT.VERTEXOFFSET);
					VK10.vkCmdDrawIndexed(commandBuffer(), indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
				}
			}
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	@Override
	public void multiDrawIndexed(final @NotNull PointerBuffer firstIndexOffsets, final @NotNull IntBuffer indexCounts, final @NotNull IntBuffer vertexOffsets, final int drawCount) {
		throw new UnsupportedOperationException("Vulkan does not support the multiDrawDirectSeparate device feature");
	}

	@Override
	public void drawIndexedIndirect(final @NotNull GpuBufferSlice commands, final int drawCount) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			long buf = ((Vk11GpuBuffer)commands.buffer()).vkBuffer();
			if(device.features.multiDrawIndirect())
				VK10.vkCmdDrawIndexedIndirect(
					commandBuffer(), buf, commands.offset(), drawCount, VkDrawIndexedIndirectCommand.SIZEOF
				);
			else {
				long offset = commands.offset();
				int stride = VkDrawIndexedIndirectCommand.SIZEOF;
				for(int i = 0; i < drawCount; i++){
					VK10.vkCmdDrawIndexedIndirect(commandBuffer(), buf, offset + (long) i *stride, 1, stride);
				}
			}
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	@Override
	public void draw(final int vertexCount, final int instanceCount, final int firstVertex, final int firstInstance) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			VK10.vkCmdDraw(commandBuffer(), vertexCount, instanceCount, firstVertex, firstInstance);
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	@Override
	public void multiDraw(final @NotNull IntBuffer drawParameters, final int instanceCount, final int firstInstance, final int drawCount) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			if (device.features.multiDraw()) {
				EXTMultiDraw.nvkCmdDrawMultiEXT(
					commandBuffer(), drawCount, MemoryUtil.memAddress(drawParameters), instanceCount, firstInstance, VkMultiDrawInfoEXT.SIZEOF
				);
			} else {
				long baseAddress = MemoryUtil.memAddress(drawParameters);
				for (int i = 0; i < drawCount; i++) {
					long commandAddress = baseAddress + (long)i * VkMultiDrawInfoEXT.SIZEOF;
					int firstVertex = MemoryUtil.memGetInt(commandAddress + VkMultiDrawInfoEXT.FIRSTVERTEX);
					int vertexCount = MemoryUtil.memGetInt(commandAddress + VkMultiDrawInfoEXT.VERTEXCOUNT);
					VK10.vkCmdDraw(commandBuffer(), vertexCount, instanceCount, firstVertex, firstInstance);
				}
			}
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	@Override
	public void multiDraw(final @NotNull IntBuffer firstVertices, final @NotNull IntBuffer vertexCounts, final int drawCount) {
		throw new UnsupportedOperationException("Vulkan does not support the multiDrawDirectSeparate device feature");
	}

	@Override
	public void drawIndirect(final @NotNull GpuBufferSlice commands, final int drawCount) {
		if (pipeline != null && pipeline.isValid()) {
			pushDescriptors();
			long buf = ((Vk11GpuBuffer)commands.buffer()).vkBuffer();
			if(device.features.multiDrawIndirect())
				VK10.vkCmdDrawIndirect(commandBuffer(), buf, commands.offset(), drawCount, VkDrawIndirectCommand.SIZEOF);
			else {
				long offset = commands.offset();
				int stride = VkDrawIndirectCommand.SIZEOF;
				for(int i = 0; i < drawCount; i++){
					VK10.vkCmdDrawIndirect(commandBuffer(), buf, offset + (long) i *stride, 1, stride);
				}
			}
		} else {
			throw new IllegalStateException("Pipeline is missing or not valid");
		}
	}

	private void pushDescriptors() {
		if (!anyDescriptorDirty) {
			return;
		}
		assert pipeline != null;

		Vk11BindGroupLayout layout = pipeline.layout;
		Vk11DescriptorPool pool = pipeline.descriptorPool;
		int frameIndex = encoder.currentSubmitIndex();
		int numEntries = layout.entries().size();

		try (
			MemoryStack stack = MemoryStack.stackPush();
			Vk11DescriptorPool.DescriptorSetAlloc update = pool.allocateSet(stack, numEntries, frameIndex)
		) {
			for (int i = 0; i < numEntries; i++) {
				Vk11BindGroupLayout.Entry entry = layout.entries().get(i);
				int binding = entry.binding();
				Object value = binding < uniforms.length ? uniforms[binding] : null;
				if (value == null) {
					throw new IllegalStateException("Missing uniform " + entry.name() + " at binding " + binding + " (expected " + entry.type() + ")");
				}
				switch (entry.type()) {
					case UNIFORM_BUFFER -> {
						GpuBufferSlice buffer = (GpuBufferSlice)value;
						update.addUniformBuffer(binding, ((Vk11GpuBuffer)buffer.buffer()).vkBuffer(), buffer.offset(), buffer.length());
					}
					case SAMPLED_IMAGE -> {
						TextureViewAndSampler valueAndSampler = (TextureViewAndSampler)value;
						Vk11GpuTextureView view = (Vk11GpuTextureView)valueAndSampler.view();
						Vk11GpuSampler sampler = (Vk11GpuSampler)valueAndSampler.sampler();
						update.addSampledImage(binding, view.vkImageView(), sampler.vkSampler());
					}
					case TEXEL_BUFFER -> {
						GpuBufferSlice buffer = (GpuBufferSlice)value;
						LongBuffer bufferViewPtr = stack.callocLong(1);
						try (MemoryStack innerStack = stack.push()) {
							assert entry.texelBufferFormat() != null;
							VkBufferViewCreateInfo viewCreateInfo = VkBufferViewCreateInfo.calloc(innerStack).sType$Default();
							viewCreateInfo.buffer(((Vk11GpuBuffer)buffer.buffer()).vkBuffer());
							viewCreateInfo.offset(buffer.offset());
							viewCreateInfo.range(buffer.length());
							viewCreateInfo.format(Vk11Const.toVk(entry.texelBufferFormat()));
							Vk11Utils.crashIfFailure(
								VK10.vkCreateBufferView(device.vkDevice(), viewCreateInfo, null, bufferViewPtr), "Couldn't create buffer view for texel buffer"
							);
							long bufferViewHandle = bufferViewPtr.get(0);
							encoder.queueForDestroy(() -> VK10.vkDestroyBufferView(device.vkDevice(), bufferViewHandle, null));
						}
						update.addTexelBuffer(binding, bufferViewPtr.get(0));
					}
					case INPUT_ATTACHMENT -> {
						Vk11GpuTextureView view = (Vk11GpuTextureView)(GpuTextureView)value;
						update.addInputAttachment(binding, view.vkImageView());
					}
				}
			}
			update.updateAndBind(commandBuffer(), pipeline.pipelineLayout);
		}

		anyDescriptorDirty = false;
	}

	@Override
	public void writeTimestamp(final @NotNull GpuQueryPool pool, final int index) {
		long queryPool = ((Vk11QueryPool)pool).vkQueryPool();
		VK10.vkCmdResetQueryPool(commandBuffer(), queryPool, index, 1);
		VK10.vkCmdWriteTimestamp(commandBuffer(), VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, index);
	}

	public Supplier<String> getLabel() {
		return label;
	}

	public VkCommandBuffer getCommandBuffer(){
		return commandBuffer;
	}

	public Vk11RenderPipeline getPipeline(){
		return pipeline;
	}
}

package git.artdeell.artvk;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding.Buffer;

@Environment(EnvType.CLIENT)
public record Vk11BindGroupLayout(long handle, List<Vk11BindGroupLayout.Entry> entries) {
	public static final Vk11BindGroupLayout INVALID_LAYOUT = new Vk11BindGroupLayout(0L, List.of());

	public static Vk11BindGroupLayout fromCreateInfo(final Vk11Device device, final CompiledRenderPipeline.CreateInfo info) {
		List<Entry> entries = new ArrayList<>(info.uniforms().size());
		for (CompiledRenderPipeline.CreateInfo.Uniform uniform : info.uniforms()) {
			Vk11BindGroupEntryType type = switch (uniform.type()) {
				case UNIFORM_BUFFER -> Vk11BindGroupEntryType.UNIFORM_BUFFER;
				case COMBINED_IMAGE_SAMPLER -> Vk11BindGroupEntryType.SAMPLED_IMAGE;
				case TEXEL_BUFFER -> Vk11BindGroupEntryType.TEXEL_BUFFER;
				case INPUT_ATTACHMENT -> Vk11BindGroupEntryType.INPUT_ATTACHMENT;
			};
			entries.add(new Entry(type, uniform.name(), uniform.gpuFormat(), uniform.binding()));
		}
		return create(device, entries, info.name());
	}

	public static Vk11BindGroupLayout create(final Vk11Device device, final List<Vk11BindGroupLayout.Entry> entries, final String name) {
		long layoutHandle;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			Buffer bindings = VkDescriptorSetLayoutBinding.calloc(entries.size(), stack);

			for (int i = 0; i < entries.size(); i++) {
				Vk11BindGroupLayout.Entry entry = entries.get(i);
				VkDescriptorSetLayoutBinding binding = VkDescriptorSetLayoutBinding.calloc(stack).descriptorType(switch (entry.type()) {
					case UNIFORM_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
					case SAMPLED_IMAGE -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
					case TEXEL_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
					case INPUT_ATTACHMENT -> VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
				}).descriptorCount(1).binding(entry.binding()).stageFlags(
					entry.type() == Vk11BindGroupEntryType.INPUT_ATTACHMENT
						? VK10.VK_SHADER_STAGE_FRAGMENT_BIT
						: VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT
				);
				bindings.put(binding);
			}

			bindings.flip();
			VkDescriptorSetLayoutCreateInfo setCreateInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
			VkDescriptorSetLayoutCreateInfo.nbindingCount(setCreateInfo.address(), entries.size());
			LongBuffer pointer = stack.callocLong(1);
			Vk11Utils.crashIfFailure(VK10.vkCreateDescriptorSetLayout(device.vkDevice(), setCreateInfo, null, pointer), "Can't set layout for " + name);
			layoutHandle = pointer.get(0);
		}

		return new Vk11BindGroupLayout(layoutHandle, entries);
	}

	@Environment(EnvType.CLIENT)
	public record Entry(Vk11BindGroupEntryType type, String name, @Nullable GpuFormat texelBufferFormat, int binding) {
	}

	@Environment(EnvType.CLIENT)
	public enum Vk11BindGroupEntryType {
		UNIFORM_BUFFER,
		SAMPLED_IMAGE,
		TEXEL_BUFFER,
		INPUT_ATTACHMENT
	}
}

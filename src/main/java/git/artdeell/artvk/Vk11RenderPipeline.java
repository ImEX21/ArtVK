package git.artdeell.artvk;

import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.StencilTest;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.LongBuffer;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo.Buffer;

@Environment(EnvType.CLIENT)
public class Vk11RenderPipeline implements BackendRenderPipeline, Destroyable {
	public final CompiledRenderPipeline.CreateInfo info;
	public final Vk11Device device;
	public final long pipeline;
	public final long pipelineLayout;
	public final Vk11BindGroupLayout layout;
	public final Vk11DescriptorPool descriptorPool;
	public final LongArrayList shaderModules = new LongArrayList();
	public final List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms;
	public final int maxUniformBinding;
	private boolean closed;

	public Vk11RenderPipeline(
		final CompiledRenderPipeline.CreateInfo info,
		final Vk11Device device,
		final long pipeline,
		final long pipelineLayout,
		final Vk11BindGroupLayout layout,
		final Vk11DescriptorPool descriptorPool,
		final LongArrayList shaderModules
	) {
		this.info = info;
		this.device = device;
		this.pipeline = pipeline;
		this.pipelineLayout = pipelineLayout;
		this.layout = layout;
		this.descriptorPool = descriptorPool;
		this.shaderModules.addAll(shaderModules);
		this.uniforms = info.uniforms();
		int maxBinding = 0;
		for (CompiledRenderPipeline.CreateInfo.Uniform uniform : this.uniforms) {
			maxBinding = Math.max(maxBinding, uniform.binding());
		}
		this.maxUniformBinding = maxBinding;
	}

	public boolean isValid() {
		return this.pipeline != 0L;
	}

	public static Vk11RenderPipeline compile(final Vk11Device device, final CompiledRenderPipeline.CreateInfo info) {
		Vk11BindGroupLayout layout = null;
		long pipelineLayout = 0L;
		final LongArrayList shaderModules = new LongArrayList();
		long pipeline = 0L;
		Vk11DescriptorPool descriptorPool = null;
		try {
		layout = Vk11BindGroupLayout.fromCreateInfo(device, info);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPipelineLayoutCreateInfo createInfo = VkPipelineLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pSetLayouts(stack.longs(layout.handle()));
			VkPipelineLayoutCreateInfo.nsetLayoutCount(createInfo.address(), 1);
			if (info.pushConstantsSize() > 0) {
				VkPushConstantRange.Buffer range = VkPushConstantRange.calloc(1, stack)
						.stageFlags(VK10.VK_SHADER_STAGE_ALL)
						.offset(0)
						.size(info.pushConstantsSize());
				createInfo.pPushConstantRanges(range);
				VkPipelineLayoutCreateInfo.npushConstantRangeCount(createInfo.address(), 1);
			}
			LongBuffer pointer = stack.callocLong(1);
			Vk11Utils.crashIfFailure(
				VK10.vkCreatePipelineLayout(device.vkDevice(), createInfo, null, pointer), "Can't create pipeline layout for " + info.name()
			);
			pipelineLayout = pointer.get(0);
			device.instance().debug().setObjectName(device.vkDevice(), VK10.VK_OBJECT_TYPE_PIPELINE_LAYOUT, pipelineLayout, () -> "Pipeline layout for " + info.name());
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			List<SpvModule> shaders = info.shaders();
			Buffer shaderStages = VkPipelineShaderStageCreateInfo.calloc(shaders.size(), stack);
			for (SpvModule module : shaders) {
				VkShaderModuleCreateInfo moduleCreateInfo = VkShaderModuleCreateInfo.calloc(stack)
					.sType$Default()
					.pCode(module.spv());
				VkShaderModuleCreateInfo.ncodeSize(moduleCreateInfo.address(), module.spv().remaining());
				LongBuffer pointer = stack.callocLong(1);
				Vk11Utils.crashIfFailure(
					VK10.vkCreateShaderModule(device.vkDevice(), moduleCreateInfo, null, pointer),
					"Can't create shader module for " + module.name() + " (" + module.type() + ") in " + info.name()
				);
				long moduleHandle = pointer.get(0);
				shaderModules.add(moduleHandle);
				device.instance().debug().setObjectName(device.vkDevice(), VK10.VK_OBJECT_TYPE_SHADER_MODULE, moduleHandle, () -> module.name() + " (" + module.type() + ")");
				VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
					.sType$Default()
					.stage(Vk11Const.toVk(module.type()))
					.module(moduleHandle)
					.pName(stack.UTF8(module.entryPoint()));
				shaderStages.put(stage);
			}
			shaderStages.flip();

			List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers = info.vertexBuffers();
			VkVertexInputBindingDescription.Buffer vertexBindingDescriptions = VkVertexInputBindingDescription.calloc(vertexBuffers.size(), stack);
			VkVertexInputBindingDivisorDescriptionEXT.Buffer vertexBindingDivisorDescriptions = VkVertexInputBindingDivisorDescriptionEXT.calloc(vertexBuffers.size(), stack);
			for (CompiledRenderPipeline.CreateInfo.VertexBuffer vertexBuffer : vertexBuffers) {
				VkVertexInputBindingDescription bindingDescription = VkVertexInputBindingDescription.calloc(stack)
					.binding(vertexBuffer.bufferSlot())
					.stride(vertexBuffer.stride())
					.inputRate(vertexBuffer.stepRate() > 0 ? VK10.VK_VERTEX_INPUT_RATE_INSTANCE : VK10.VK_VERTEX_INPUT_RATE_VERTEX);
				vertexBindingDescriptions.put(bindingDescription);
				if (vertexBuffer.stepRate() > 0) {
					if (device.features.vertexAttributeDivisor()) {
						VkVertexInputBindingDivisorDescriptionEXT divisorBinding = VkVertexInputBindingDivisorDescriptionEXT.calloc(stack)
							.binding(vertexBuffer.bufferSlot())
							.divisor(vertexBuffer.stepRate());
						vertexBindingDivisorDescriptions.put(divisorBinding);
					} else if (vertexBuffer.stepRate() > 1) {
						throw new IllegalStateException("Device does not support instance attribute divisor above 1");
					}
				}
			}
			vertexBindingDescriptions.flip();
			vertexBindingDivisorDescriptions.flip();

			List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings = info.attribBindings();
			VkVertexInputAttributeDescription.Buffer vertexAttributeDescriptions = VkVertexInputAttributeDescription.calloc(attribBindings.size(), stack);
			for (CompiledRenderPipeline.CreateInfo.AttribBinding attrib : attribBindings) {
				VkVertexInputAttributeDescription attributeDescription = VkVertexInputAttributeDescription.calloc(stack)
					.location(attrib.location())
					.binding(attrib.bufferSlot())
					.offset(attrib.offset())
					.format(Vk11Const.toVk(attrib.format()));
				vertexAttributeDescriptions.put(attributeDescription);
			}
			vertexAttributeDescriptions.flip();

			VkPipelineVertexInputDivisorStateCreateInfoEXT vertexInputDivisorState = VkPipelineVertexInputDivisorStateCreateInfoEXT.calloc(stack)
				.sType$Default()
				.pVertexBindingDivisors(vertexBindingDivisorDescriptions);
			VkPipelineVertexInputDivisorStateCreateInfo.nvertexBindingDivisorCount(
				vertexInputDivisorState.address(), vertexBindingDivisorDescriptions.remaining()
			);
			VkPipelineVertexInputStateCreateInfo vertexInputState = VkPipelineVertexInputStateCreateInfo.calloc(stack)
				.sType$Default()
				.pVertexAttributeDescriptions(vertexAttributeDescriptions)
				.pVertexBindingDescriptions(vertexBindingDescriptions);
			VkPipelineVertexInputStateCreateInfo.nvertexAttributeDescriptionCount(vertexInputState.address(), attribBindings.size());
			VkPipelineVertexInputStateCreateInfo.nvertexBindingDescriptionCount(vertexInputState.address(), vertexBuffers.size());
			if (vertexInputDivisorState.vertexBindingDivisorCount() > 0) {
				vertexInputState.pNext(vertexInputDivisorState);
			}

			VkPipelineInputAssemblyStateCreateInfo inputAssemblyState = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
				.sType$Default()
				.topology(Vk11Const.toVk(info.primitiveTopology()));

			int polygonMode;
			if (!device.features.fillModeNonSolid()) polygonMode = VK10.VK_POLYGON_MODE_FILL;
			else polygonMode = Vk11Const.toVk(info.polygonMode());

			VkPipelineRasterizationStateCreateInfo rasterizationState = VkPipelineRasterizationStateCreateInfo.calloc(stack)
				.sType$Default()
				.polygonMode(polygonMode)
				.cullMode(info.cull() ? VK10.VK_CULL_MODE_BACK_BIT : VK10.VK_CULL_MODE_NONE)
				.frontFace(VK10.VK_FRONT_FACE_CLOCKWISE)
				.lineWidth(1.0F);
			VkPipelineDepthStencilStateCreateInfo depthStencilState = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
			DepthStencilState state = info.depthStencilState();
			if (state != null) {
				rasterizationState.depthBiasEnable(
					state.depthBiasConstant() != 0.0F || state.depthBiasScaleFactor() != 0.0F
				);
				rasterizationState.depthBiasConstantFactor(state.depthBiasConstant());
				rasterizationState.depthBiasSlopeFactor(state.depthBiasScaleFactor());
				depthStencilState.depthTestEnable(true);
				depthStencilState.depthWriteEnable(state.writeDepth());
				depthStencilState.depthCompareOp(Vk11Const.toVk(state.depthTest()));
				StencilTest stencilTest = state.stencilTest();
				if (stencilTest != null) {
					depthStencilState.stencilTestEnable(true);
					setupStencilState(stencilTest.front(), depthStencilState.front());
					setupStencilState(stencilTest.back(), depthStencilState.back());
				}
			}

			int colorAttachmentCount = info.subpass().colorAttachments().size();
			List<ColorTargetState> colorTargetStates = info.colorTargetStates();
			VkPipelineColorBlendAttachmentState.Buffer blendAttachments = VkPipelineColorBlendAttachmentState.calloc(colorAttachmentCount, stack);
			for (int i = 0; i < colorAttachmentCount; i++) {
				VkPipelineColorBlendAttachmentState blendAttachment = blendAttachments.get(i);
				ColorTargetState colorTargetState = i < colorTargetStates.size() ? colorTargetStates.get(i) : null;
				if (colorTargetState == null) {
					blendAttachment.colorWriteMask(0);
				} else {
					blendAttachment.colorWriteMask(Vk11Const.toVk(colorTargetState));
					if (colorTargetState.blendFunction().isPresent()) {
						applyBlendInformation(blendAttachment, colorTargetState.blendFunction().get());
					}
				}
			}

			VkPipelineColorBlendStateCreateInfo colorBlendState = VkPipelineColorBlendStateCreateInfo.calloc(stack)
				.sType$Default()
				.attachmentCount(colorAttachmentCount)
				.pAttachments(blendAttachments);
			VkPipelineMultisampleStateCreateInfo multisampleState = VkPipelineMultisampleStateCreateInfo.calloc(stack)
				.sType$Default()
				.rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.sampleShadingEnable(false);
			VkPipelineDynamicStateCreateInfo dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack)
				.sType$Default()
				.pDynamicStates(stack.ints(VK10.VK_DYNAMIC_STATE_VIEWPORT, VK10.VK_DYNAMIC_STATE_SCISSOR));
			VkPipelineDynamicStateCreateInfo.ndynamicStateCount(dynamicState.address(), 2);
			VkPipelineViewportStateCreateInfo viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
				.sType$Default()
				.viewportCount(1)
				.scissorCount(1);

			VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
			pipelineInfo.sType$Default();
			pipelineInfo.stageCount(shaders.size());
			pipelineInfo.pStages(shaderStages);
			pipelineInfo.pVertexInputState(vertexInputState);
			pipelineInfo.pInputAssemblyState(inputAssemblyState);
			pipelineInfo.pRasterizationState(rasterizationState);
			pipelineInfo.pDepthStencilState(depthStencilState);
			pipelineInfo.pColorBlendState(colorBlendState);
			pipelineInfo.pMultisampleState(multisampleState);
			pipelineInfo.pDynamicState(dynamicState);
			pipelineInfo.pViewportState(viewportState);
			pipelineInfo.layout(pipelineLayout);
			pipelineInfo.renderPass(device.renderPassCache().getRenderPass(info.subpass().renderPassLayout()));
			pipelineInfo.subpass(info.subpass().index());

			LongBuffer pointer = stack.callocLong(1);
			Vk11Utils.crashIfFailure(
				VK10.vkCreateGraphicsPipelines(device.vkDevice(), 0L, pipelineInfo, null, pointer), "Failed to create pipeline " + info.name()
			);
			pipeline = pointer.get(0);
			device.instance().debug().setObjectName(device.vkDevice(), VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, () -> "Pipeline for " + info.name());
			descriptorPool = new Vk11DescriptorPool(device, device.createCommandEncoder(), layout);
			return new Vk11RenderPipeline(info, device, pipeline, pipelineLayout, layout, descriptorPool, shaderModules);
		}
		} catch (RuntimeException | Error e) {
			if (descriptorPool != null) {
				descriptorPool.destroy();
			}
			if (pipeline != 0L) {
				VK10.vkDestroyPipeline(device.vkDevice(), pipeline, null);
			}
			if (pipelineLayout != 0L) {
				VK10.vkDestroyPipelineLayout(device.vkDevice(), pipelineLayout, null);
			}
			for (int i = 0; i < shaderModules.size(); i++) {
				VK10.vkDestroyShaderModule(device.vkDevice(), shaderModules.getLong(i), null);
			}
			if (layout != null && layout.handle() != 0L) {
				VK10.vkDestroyDescriptorSetLayout(device.vkDevice(), layout.handle(), null);
			}
			throw e;
		}
	}

	private static void setupStencilState(final StencilTest.PerFace face, final VkStencilOpState state) {
		state.failOp(Vk11Const.toVk(face.fail()));
		state.passOp(Vk11Const.toVk(face.pass()));
		state.depthFailOp(Vk11Const.toVk(face.depthFail()));
		state.compareOp(Vk11Const.toVk(face.compare()));
		state.compareMask(face.compareMask() & 0xFF);
		state.writeMask(face.writeMask() & 0xFF);
		state.reference(face.reference() & 0xFF);
	}

	private static void applyBlendInformation(final VkPipelineColorBlendAttachmentState blendAttachment, final BlendFunction blendFunction) {
		blendAttachment.blendEnable(true)
			.srcColorBlendFactor(Vk11Const.toVk(blendFunction.color().sourceFactor()))
			.dstColorBlendFactor(Vk11Const.toVk(blendFunction.color().destFactor()))
			.colorBlendOp(Vk11Const.toVk(blendFunction.color().op()))
			.srcAlphaBlendFactor(Vk11Const.toVk(blendFunction.alpha().sourceFactor()))
			.dstAlphaBlendFactor(Vk11Const.toVk(blendFunction.alpha().destFactor()))
			.alphaBlendOp(Vk11Const.toVk(blendFunction.alpha().op()));
	}

	@Override
	public boolean isClosed() {
		return this.closed;
	}

	@Override
	public void close() {
		if (!this.closed) {
			this.closed = true;
			this.device.createCommandEncoder().queueForDestroy(this);
		}
	}

	public void destroy() {
		if (this.pipeline != 0L) {
			VK10.vkDestroyPipeline(this.device.vkDevice(), this.pipeline, null);
		}
		VK10.vkDestroyPipelineLayout(this.device.vkDevice(), this.pipelineLayout, null);
		VK10.vkDestroyDescriptorSetLayout(this.device.vkDevice(), this.layout.handle(), null);
		this.descriptorPool.destroy();
		for (int i = 0; i < this.shaderModules.size(); i++) {
			VK10.vkDestroyShaderModule(this.device.vkDevice(), this.shaderModules.getLong(i), null);
		}
	}
}

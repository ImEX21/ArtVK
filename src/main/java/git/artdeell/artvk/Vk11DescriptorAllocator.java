package git.artdeell.artvk;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.lwjgl.vulkan.VkDescriptorPoolSize.Buffer;

@Environment(EnvType.CLIENT)
public class Vk11DescriptorAllocator implements Destroyable {
	private static final int INITIAL_CHUNK_SETS = 64;
	private static final int GROW_CHUNK_SETS = 256;

	private final Vk11Device device;
	private final FrameState[] frames = new FrameState[Vk11CommandEncoder.MAX_SUBMITS_IN_FLIGHT];
	private boolean destroyed = false;

	public Vk11DescriptorAllocator(final Vk11Device device) {
		this.device = device;

		for (int i = 0; i < this.frames.length; i++) {
			this.frames[i] = new FrameState();
		}
	}

	public DescriptorSetAlloc allocateSet(
		final MemoryStack memoryStack,
		final Vk11BindGroupLayout layout,
		final int frameIndex
	) {
		if (this.destroyed) {
			throw new IllegalStateException("Descriptor allocator is already destroyed");
		}

		long layoutHandle = layout.handle();
		LayoutPools pools = this.frames[frameIndex].layoutPools.computeIfAbsent(
			layoutHandle, ignored -> new LayoutPools(LayoutUsage.of(layout))
		);
		long set = pools.takeSet(layoutHandle);
		return new DescriptorSetAlloc(memoryStack, layout.entries().size(), set);
	}

	public void resetFrame(final int frameIndex) {
		if (this.destroyed) {
			return;
		}

		this.frames[frameIndex].reset();
	}

	public void freeLayout(final long layoutHandle) {
		if (this.destroyed || layoutHandle == 0L) {
			return;
		}

		for (FrameState frame : this.frames) {
			LayoutPools pools = frame.layoutPools.remove(layoutHandle);
			if (pools != null) {
				pools.destroy();
			}
		}
	}

	@Override
	public void destroy() {
		if (this.destroyed) {
			return;
		}

		this.destroyed = true;
		for (FrameState frame : this.frames) {
			frame.destroy();
		}
	}

	private Chunk createChunk(final long layoutHandle, final LayoutUsage usage, final int setCount) {
		long pool;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			int poolSizeCount = (usage.uniformBuffers > 0 ? 1 : 0)
				+ (usage.sampledImages > 0 ? 1 : 0)
				+ (usage.texelBuffers > 0 ? 1 : 0);
			Buffer poolSizes = VkDescriptorPoolSize.calloc(poolSizeCount, stack);
			int index = 0;

			if (usage.uniformBuffers > 0) {
				poolSizes.get(index++).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(usage.uniformBuffers * setCount);
			}
			if (usage.sampledImages > 0) {
				poolSizes.get(index++).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(usage.sampledImages * setCount);
			}
			if (usage.texelBuffers > 0) {
				poolSizes.get(index++).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(usage.texelBuffers * setCount);
			}

			VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
				.sType$Default()
				.maxSets(setCount)
				.pPoolSizes(poolSizes);
			LongBuffer poolPtr = stack.callocLong(1);
			Vk11Utils.crashIfFailure(
				VK10.vkCreateDescriptorPool(this.device.vkDevice(), poolInfo, null, poolPtr),
				"Failed to create descriptor pool"
			);
			pool = poolPtr.get(0);
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer layouts = stack.callocLong(setCount);
			for (int i = 0; i < setCount; i++) {
				layouts.put(i, layoutHandle);
			}

			VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
				.sType$Default()
				.descriptorPool(pool)
				.pSetLayouts(layouts);
			LongBuffer outSets = stack.callocLong(setCount);
			int result = VK10.vkAllocateDescriptorSets(this.device.vkDevice(), allocInfo, outSets);
			if (result < 0) {
				VK10.vkDestroyDescriptorPool(this.device.vkDevice(), pool, null);
				Vk11Utils.crashIfFailure(result, "Failed to allocate descriptor sets");
			}

			long[] sets = new long[setCount];
			for (int i = 0; i < setCount; i++) {
				sets[i] = outSets.get(i);
			}

			return new Chunk(pool, sets);
		}
	}

	public class DescriptorSetAlloc implements AutoCloseable {
		private final MemoryStack memoryStack;
		private final VkWriteDescriptorSet.Buffer writes;
		private final long descriptorSet;
		private int index = 0;

		public DescriptorSetAlloc(final MemoryStack memoryStack, final int nWrites, final long descriptorSet) {
			this.memoryStack = memoryStack.push();
			this.writes = VkWriteDescriptorSet.calloc(nWrites, memoryStack);
			this.descriptorSet = descriptorSet;
		}

		public void addUniformBuffer(final int binding, final long buffer, final long offset, final long range) {
			VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, this.memoryStack);
			bufferInfo.buffer(buffer);
			bufferInfo.offset(offset);
			bufferInfo.range(range);

			this.writes.get(this.index++)
				.sType$Default()
				.dstSet(this.descriptorSet)
				.dstBinding(binding)
				.dstArrayElement(0)
				.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
				.descriptorCount(1)
				.pBufferInfo(bufferInfo);
		}

		public void addTexelBuffer(final int binding, final long bufferView) {
			LongBuffer bvPtr = this.memoryStack.longs(bufferView);

			this.writes.get(this.index++)
				.sType$Default()
				.dstSet(this.descriptorSet)
				.dstBinding(binding)
				.dstArrayElement(0)
				.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
				.descriptorCount(1)
				.pTexelBufferView(bvPtr);
		}

		public void addSampledImage(final int binding, final long imageView, final long sampler) {
			VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, this.memoryStack);
			imageInfo.sampler(sampler);
			imageInfo.imageView(imageView);
			imageInfo.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

			this.writes.get(this.index++)
				.sType$Default()
				.dstSet(this.descriptorSet)
				.dstBinding(binding)
				.dstArrayElement(0)
				.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
				.descriptorCount(1)
				.pImageInfo(imageInfo);
		}

		public void updateAndBind(final VkCommandBuffer commandBuffer, final long pipelineLayout) {
			if (this.index != this.writes.capacity()) {
				throw new IllegalStateException("Descriptor set has " + this.writes.capacity() + " bindings, but " + this.index + " were written");
			}

			VK10.vkUpdateDescriptorSets(Vk11DescriptorAllocator.this.device.vkDevice(), this.writes, null);
			VK10.vkCmdBindDescriptorSets(
				commandBuffer,
				VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
				pipelineLayout,
				0,
				this.memoryStack.longs(this.descriptorSet),
				null
			);
		}

		@Override
		public void close() {
			this.memoryStack.pop();
		}
	}

	private class FrameState {
		private final HashMap<Long, LayoutPools> layoutPools = new HashMap<>();

		void reset() {
			for (LayoutPools pools : this.layoutPools.values()) {
				pools.reset();
			}
		}

		void destroy() {
			for (LayoutPools pools : this.layoutPools.values()) {
				pools.destroy();
			}
			this.layoutPools.clear();
		}
	}

	private class LayoutPools {
		private final LayoutUsage usage;
		private final ArrayList<Chunk> chunks = new ArrayList<>();
		private int chunkCursor = 0;
		private int nextSetInChunk = 0;

		LayoutPools(final LayoutUsage usage) {
			this.usage = usage;
		}

		void reset() {
			this.chunkCursor = 0;
			this.nextSetInChunk = 0;
		}

		long takeSet(final long layoutHandle) {
			while (this.chunkCursor < this.chunks.size()) {
				Chunk chunk = this.chunks.get(this.chunkCursor);
				if (this.nextSetInChunk < chunk.sets.length) {
					return chunk.sets[this.nextSetInChunk++];
				}

				this.chunkCursor++;
				this.nextSetInChunk = 0;
			}

			int setCount = this.chunks.isEmpty() ? INITIAL_CHUNK_SETS : GROW_CHUNK_SETS;
			Chunk chunk = Vk11DescriptorAllocator.this.createChunk(layoutHandle, this.usage, setCount);
			this.chunks.add(chunk);
			this.chunkCursor = this.chunks.size() - 1;
			this.nextSetInChunk = 1;
			return chunk.sets[0];
		}

		void destroy() {
			for (Chunk chunk : this.chunks) {
				chunk.destroy();
			}
			this.chunks.clear();
		}
	}

	private class Chunk {
		private final long pool;
		private final long[] sets;

		Chunk(final long pool, final long[] sets) {
			this.pool = pool;
			this.sets = sets;
		}

		void destroy() {
			VK10.vkDestroyDescriptorPool(Vk11DescriptorAllocator.this.device.vkDevice(), this.pool, null);
		}
	}

	private record LayoutUsage(int uniformBuffers, int sampledImages, int texelBuffers) {
		static LayoutUsage of(final Vk11BindGroupLayout layout) {
			int uniformBuffers = 0;
			int sampledImages = 0;
			int texelBuffers = 0;

			for (Vk11BindGroupLayout.Entry entry : layout.entries()) {
				switch (entry.type()) {
					case UNIFORM_BUFFER -> uniformBuffers++;
					case SAMPLED_IMAGE -> sampledImages++;
					case TEXEL_BUFFER -> texelBuffers++;
				}
			}

			return new LayoutUsage(uniformBuffers, sampledImages, texelBuffers);
		}
	}
}

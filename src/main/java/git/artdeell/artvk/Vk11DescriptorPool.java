package git.artdeell.artvk;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.lwjgl.vulkan.VkDescriptorPoolSize.Buffer;

@Environment(EnvType.CLIENT)
public class Vk11DescriptorPool implements Destroyable {
	public static final int SETS_PER_FRAME = 1512;
    public static final int SET_PREALLOCATE_COUNT = 504;
    public static final int RECLAIM_THRESHOLD = 504;

	private final Vk11Device device;
    private final PoolObject[] pools = new PoolObject[Vk11CommandEncoder.MAX_SUBMITS_IN_FLIGHT];
    private final LongBuffer bindGroupLayouts;
	private boolean destroyed;

	public Vk11DescriptorPool(final Vk11Device device, final Vk11CommandEncoder encoder, final Vk11BindGroupLayout layout) {
		this.device = device;
        long bindGroupLayout = layout.handle();
        bindGroupLayouts = MemoryUtil.memAllocLong(SET_PREALLOCATE_COUNT);
        for(int i = 0; i < SET_PREALLOCATE_COUNT; i++) bindGroupLayouts.put(i, bindGroupLayout);

		int uniformBufferCount = 0;
		int sampledImageCount = 0;
		int texelBufferCount = 0;
		int inputAttachmentCount = 0;

		for (Vk11BindGroupLayout.Entry entry : layout.entries()) {
			switch (entry.type()) {
				case UNIFORM_BUFFER -> uniformBufferCount++;
				case SAMPLED_IMAGE -> sampledImageCount++;
				case TEXEL_BUFFER -> texelBufferCount++;
				case INPUT_ATTACHMENT -> inputAttachmentCount++;
			}
		}

        try {
            for(int i = 0; i < pools.length; i++) {
                pools[i] = new PoolObject(uniformBufferCount, sampledImageCount, texelBufferCount, inputAttachmentCount);
            }
        } catch (RuntimeException | Error e) {
            for (PoolObject pool : pools) {
                if (pool != null) {
                    pool.destroy();
                }
            }
            MemoryUtil.memFree(bindGroupLayouts);
            throw e;
        }
		encoder.registerDescriptorPool(this);
	}

    public boolean isCapacityLow(int frameIndex) {
        return pools[frameIndex].isOverCapacityThreshold();
    }

	public DescriptorSetAlloc allocateSet(final MemoryStack memoryStack, final int numWrites, final int frameIndex) {
        long currentSet = pools[frameIndex].takeSet();
        return new DescriptorSetAlloc(memoryStack, numWrites, currentSet);
	}

	public void resetFrame(final int frameIndex) {
		pools[frameIndex].reset();
	}

	@Override
	public void destroy() {
		if (this.destroyed) return;
		this.destroyed = true;
		this.device.createCommandEncoder().unregisterDescriptorPool(this);
		for(PoolObject pool : pools) pool.destroy();
		MemoryUtil.memFree(this.bindGroupLayouts);
	}

    public class DescriptorSetAlloc implements AutoCloseable {
        private final MemoryStack memoryStack;
        private final VkWriteDescriptorSet.Buffer writes;
        private final long descriptorSet;
        private int index = 0;
        public DescriptorSetAlloc(MemoryStack memoryStack, int nWrites, long descriptorSet) {
            this.memoryStack = memoryStack.push();
            writes = VkWriteDescriptorSet.calloc(nWrites, memoryStack);
            this.descriptorSet = descriptorSet;
        }

        public void addUniformBuffer(final int binding, final long buffer, final long offset, final long range) {
            VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, memoryStack);
            bufferInfo.buffer(buffer);
            bufferInfo.offset(offset);
            bufferInfo.range(range);

            writes.get(index++)
                    .sType$Default()
                    .dstSet(descriptorSet)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1)
                    .pBufferInfo(bufferInfo);
        }

        public void addTexelBuffer(final int binding, final long bufferView) {
            LongBuffer bvPtr = memoryStack.longs(bufferView);

            writes.get(index++)
                    .sType$Default()
                    .dstSet(descriptorSet)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                    .descriptorCount(1)
                    .pTexelBufferView(bvPtr);

        }

        public void addSampledImage(final int binding, final long imageView, final long sampler) {
            VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, memoryStack);
            imageInfo.sampler(sampler);
            imageInfo.imageView(imageView);
            imageInfo.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            writes.get(index++)
                    .sType$Default()
                    .dstSet(descriptorSet)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .pImageInfo(imageInfo);
        }

        public void addInputAttachment(final int binding, final long imageView) {
            VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, memoryStack);
            imageInfo.sampler(0L);
            imageInfo.imageView(imageView);
            imageInfo.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

            writes.get(index++)
                    .sType$Default()
                    .dstSet(descriptorSet)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)
                    .descriptorCount(1)
                    .pImageInfo(imageInfo);
        }

        public void updateAndBind(VkCommandBuffer commandBuffer, long pipelineLayout) {
            VK10.vkUpdateDescriptorSets(device.vkDevice(), writes, null);
            VK10.vkCmdBindDescriptorSets(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, memoryStack.longs(descriptorSet), null);
        }

        @Override
        public void close() {
            memoryStack.pop();
        }
    }

    private class PoolObject {
        private final int uniformBufferCount;
        private final int sampledImageCount;
        private final int texelBufferCount;
        private final int inputAttachmentCount;
        private final List<Chunk> chunks = new ArrayList<>();

        public PoolObject(int uniformBufferCount, int sampledImageCount, int texelBufferCount, int inputAttachmentCount) {
            this.uniformBufferCount = uniformBufferCount;
            this.sampledImageCount = sampledImageCount;
            this.texelBufferCount = texelBufferCount;
            this.inputAttachmentCount = inputAttachmentCount;
            this.chunks.add(this.createChunk());
        }

        private Buffer buildPoolSizes(MemoryStack stack) {
            int poolSizeCount = 0;
            if (uniformBufferCount > 0) poolSizeCount++;
            if (sampledImageCount > 0) poolSizeCount++;
            if (texelBufferCount > 0) poolSizeCount++;
            if (inputAttachmentCount > 0) poolSizeCount++;
            if (poolSizeCount == 0) poolSizeCount = 1;

            Buffer poolSizes = VkDescriptorPoolSize.calloc(poolSizeCount, stack);
            int idx = 0;
            if (uniformBufferCount == 0 && sampledImageCount == 0 && texelBufferCount == 0 && inputAttachmentCount == 0) {
                poolSizes.get(idx++).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(SETS_PER_FRAME);
            }
            if (uniformBufferCount > 0) {
                poolSizes.get(idx++).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(uniformBufferCount * SETS_PER_FRAME);
            }
            if (sampledImageCount > 0) {
                poolSizes.get(idx++).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sampledImageCount * SETS_PER_FRAME);
            }
            if (texelBufferCount > 0) {
                poolSizes.get(idx++).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(texelBufferCount * SETS_PER_FRAME);
            }
            if (inputAttachmentCount > 0) {
                poolSizes.get(idx++).type(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT).descriptorCount(inputAttachmentCount * SETS_PER_FRAME);
            }
            return poolSizes;
        }

        private Chunk createChunk() {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                return new Chunk(stack);
            }
        }

        public boolean isOverCapacityThreshold() {
            for (Chunk chunk : chunks) {
                if (chunk.numUsed >= RECLAIM_THRESHOLD) return true;
            }
            return false;
        }

        public long takeSet() {
            for (Chunk chunk : chunks) {
                if (chunk.numUsed < SETS_PER_FRAME) {
                    return chunk.takeSet();
                }
            }
            Chunk chunk = this.createChunk();
            this.chunks.add(chunk);
            return chunk.takeSet();
        }

        public void reset() {
            for (Chunk chunk : chunks) {
                chunk.reset();
            }
        }

        public void destroy() {
            for (Chunk chunk : chunks) {
                chunk.destroy();
            }
            this.chunks.clear();
        }

        private class Chunk {
            protected final long pool;
            protected final LongBuffer sets;
            private int numAllocated;
            private int numUsed;

            public Chunk(MemoryStack stack) {
                Buffer poolSizes = PoolObject.this.buildPoolSizes(stack);
                VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                        .sType$Default()
                        .maxSets(SETS_PER_FRAME)
                        .pPoolSizes(poolSizes);
                VkDescriptorPoolCreateInfo.npoolSizeCount(poolInfo.address(), poolSizes.limit());
                LongBuffer poolPtr = stack.callocLong(1);
                Vk11Utils.crashIfFailure(VK10.vkCreateDescriptorPool(device.vkDevice(), poolInfo, null, poolPtr), "Failed to create descriptor pool");
                pool = poolPtr.get(0);
                sets = MemoryUtil.memCallocLong(SETS_PER_FRAME);
                numAllocated = 0;
                numUsed = 0;
                try {
                    preallocateMore(Math.min(SET_PREALLOCATE_COUNT, SETS_PER_FRAME));
                } catch (RuntimeException | Error e) {
                    VK10.vkDestroyDescriptorPool(device.vkDevice(), pool, null);
                    MemoryUtil.memFree(sets);
                    throw e;
                }
            }

            public void preallocateMore(int count) {
                count = Math.min(count, SETS_PER_FRAME - numAllocated);
                assert count > 0 && count <= SET_PREALLOCATE_COUNT;
                LongBuffer layoutsSlice = MemoryUtil.memSlice(bindGroupLayouts, 0, count);
                LongBuffer outSetsSlice = MemoryUtil.memSlice(sets, numAllocated, count);
                try(MemoryStack stack = MemoryStack.stackPush()) {
                    VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                            .sType$Default()
                            .descriptorPool(pool)
                            .pSetLayouts(layoutsSlice);
                    VkDescriptorSetAllocateInfo.ndescriptorSetCount(allocInfo.address(), count);
                    assert allocInfo.descriptorSetCount() == count;
                    Vk11Utils.crashIfFailure(VK10.vkAllocateDescriptorSets(device.vkDevice(), allocInfo, outSetsSlice), "Failed to allocate descriptor set");
                }
                numAllocated += count;
            }

            public void reset() {
                if(numUsed > RECLAIM_THRESHOLD) {
                    Vk11Utils.crashIfFailure(VK10.vkResetDescriptorPool(device.vkDevice(), pool, 0), "Failed to reclaim descriptor pool");
                    numAllocated = 0;
                    preallocateMore(Math.min(SET_PREALLOCATE_COUNT, SETS_PER_FRAME));
                }
                numUsed = 0;
            }

            public long takeSet() {
                int nextIdx = numUsed++;
                if(nextIdx >= numAllocated) {
                    preallocateMore(Math.min(SET_PREALLOCATE_COUNT, SETS_PER_FRAME - numAllocated));
                }
                return sets.get(nextIdx);
            }

            public void destroy() {
                VK10.vkDestroyDescriptorPool(device.vkDevice(), pool, null);
                MemoryUtil.memFree(sets);
            }
        }
    }
}

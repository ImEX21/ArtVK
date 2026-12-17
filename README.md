# ArtVK
This Fabric mod for Minecraft 26.2 implements a Blaze3D backend that runs on Vulkan 1.0 devices. I got
rid of most of the big issues, however, it is still quite experimental.
## AI usage notice
AI was in heavy use during the initial development of this mod. Quite a bit of stuff doesn't make sense still,
so make sure to check out the code and send changes.
## Issues
- More RAM usage. Due to quirks of Minecraft resource loading, big descriptor sets are needed. However, this only affects the game startup
- General low performance on some GPUs. The mod currently uses VK_LAYOUT_GENERAL for all images, which destroys FPS on some GPU architectures/drivers
## Future improvements
- [x] Better descriptor set allocator
- [ ] Further code cleanup
- [ ] More?

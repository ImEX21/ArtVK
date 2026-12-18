package git.artdeell.mixin;

import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.renderpearl.api.device.DeviceInfo;
import git.artdeell.artvk.Vk11Device;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GlslCompiler.class)
public class GlslCompilerMixin {
	@Inject(method = "createBaseShaderOptions", at = @At("RETURN"))
	private void artvk$lowerShaderTargetToDeviceVersion(final DeviceInfo deviceInfo, final CallbackInfoReturnable<Long> cir) {
		int apiVersion = Vk11Device.activeDeviceApiVersion();
		if (apiVersion == VK10.VK_API_VERSION_1_0) {
			long options = cir.getReturnValue();
			Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_0);
			Shaderc.shaderc_compile_options_set_target_spirv(options, Shaderc.shaderc_spirv_version_1_0);
		} else if (apiVersion == VK11.VK_API_VERSION_1_1) {
			long options = cir.getReturnValue();
			Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_1);
			Shaderc.shaderc_compile_options_set_target_spirv(options, Shaderc.shaderc_spirv_version_1_3);
		}
	}
}

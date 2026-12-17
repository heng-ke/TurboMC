package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.widget.SliderWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 读写 SliderWidget 的 value（读给脚本、写走原版 setValue 以连带 applyValue/updateMessage）：用 accessor mixin 避免反射在生产环境失效。 */
@Mixin(SliderWidget.class)
public interface SliderWidgetAccessor {
	/** 当前归一化值 0~1。 */
	@Accessor("value")
	double turbomc$value();

	/** 设值：会自动 clamp 到 0~1，并在值变化时触发 {@code applyValue()}。 */
	@Invoker("setValue")
	void turbomc$setValue(double value);
}

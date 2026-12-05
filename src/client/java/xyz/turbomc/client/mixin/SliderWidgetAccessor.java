package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.widget.SliderWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * 滑块的读值与设值。
 *
 * <p>{@code SliderWidget} 的值是 {@code protected double value}，{@code setValue} 也是
 * {@code protected}。这两样都需要，理由分别是：</p>
 * <ul>
 *   <li><b>读</b>：{@code widget_field [value]} 要给脚本「滑块现在在哪」，没有读数就只能
 *       靠反推点击坐标，等于让脚本自己维护一份影子状态，必然漂移。</li>
 *   <li><b>写</b>：坐标反解只能落在像素网格上（约 1/142），且一旦哪天控件宽度变了，
 *       反解公式仍然「看起来能跑」但精度悄悄变差。直接调用 {@code setValue} 原版还会
 *       顺带执行 {@code applyValue()} 与 {@code updateMessage()}，是完整语义。</li>
 * </ul>
 *
 * <p><b>为什么不用反射</b>：Fabric 生产环境只 remap 方法引用、不 remap 字符串常量，
 * 按方法名反射在线上必然找不到方法。而 accessor mixin 走的是编译期解析 + 字节码 remap，
 * 签名一旦漂移会在构建/启动阶段被 {@code defaultRequire: 1} 直接拦住，不会静默失效。</p>
 *
 * <p>与同包的 {@code MinecraftClientAccessor}（{@code @Accessor("paused")}）是同一套做法，
 * 不引入 access widener 的额外构建配置。</p>
 */
@Mixin(SliderWidget.class)
public interface SliderWidgetAccessor {
	/** 当前归一化值 0~1。 */
	@Accessor("value")
	double turbomc$value();

	/** 设值：会自动 clamp 到 0~1，并在值变化时触发 {@code applyValue()}。 */
	@Invoker("setValue")
	void turbomc$setValue(double value);
}

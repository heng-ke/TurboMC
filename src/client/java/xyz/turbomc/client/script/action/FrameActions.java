package xyz.turbomc.client.script.action;

import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.script.render.FrameBox;
import xyz.turbomc.client.script.render.FrameOverlay;
import xyz.turbomc.client.script.runtime.ScriptContext;
import xyz.turbomc.client.script.runtime.ScratchCast;

/** 画框类动作：不改世界状态，调用即返回、由渲染层每帧重画；类型名 region.* 与面板分组无耦合。 */
public final class FrameActions {
	private FrameActions() {
	}

	public static void registerAll() {
		NativeRegistry.action("region.draw_frame", FrameActions::drawFrame);
		NativeRegistry.action("region.clear_frames", FrameActions::clearFrames);
	}

	/** 「画框」：按占位符顺序取 X1 Y1 Z1 X2 Y2 Z2 COLOR WIDTH，少于 7 项整条忽略；旧工程无 WIDTH 或非正数时回退配置线宽。 */
	private static void drawFrame(ScriptContext ctx, Object[] args) {
		if (args.length < 7) {
			return;
		}
		double width = args.length > 7 ? ScratchCast.toNumber(args[7]) : 0d;
		FrameOverlay.add(FrameBox.of(
				ScratchCast.toNumber(args[0]), ScratchCast.toNumber(args[1]), ScratchCast.toNumber(args[2]),
				ScratchCast.toNumber(args[3]), ScratchCast.toNumber(args[4]), ScratchCast.toNumber(args[5]),
				ScratchCast.toString(args[6]),
				width, TurboMCConfig.get().frameWidth()));
	}

	private static void clearFrames(ScriptContext ctx, Object[] args) {
		FrameOverlay.clear();
	}
}

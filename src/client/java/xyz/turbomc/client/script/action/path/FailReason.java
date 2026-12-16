package xyz.turbomc.client.script.action.path;

/**
 * 一次寻路会话的终止原因。
 *
 * <p>日志里用 {@link #text()}（保持中文原文，与既有日志文本一致）；
 * HUD 用 {@link #id()} 拼翻译键 {@code hud.turbomc.path.fail.<id>}。</p>
 *
 * <p>引入它的直接动机：path 系列的进度日志降为 {@code debug} 之后，
 * 「为什么没走成」必须换一个出口给玩家看，否则降级就变成了信息丢失。</p>
 */
public enum FailReason {
	CHUNK_UNLOADED("chunk_unloaded", "目标区块未加载"),
	TOO_FAR("too_far", "目标太远"),
	NO_ANCHOR("no_anchor", "无法创建寻路锚点"),
	PLAN_ERROR("plan_error", "规划出错"),
	NO_PATH("no_path", "无路可走"),
	NO_PROGRESS("no_progress", "半截路没迈出一步"),
	PARTIAL_STUCK("partial_stuck", "半截路不再前进"),
	STUCK("stuck", "卡住"),
	TIMEOUT("timeout", "超时"),
	OXYGEN("oxygen", "氧气不足"),
	TELEPORT("teleport", "位置突变"),
	LEFT_WORLD("left_world", "离开世界"),
	CANCELLED("cancelled", "中止"),
	ARRIVED("arrived", "到达");

	private final String id;
	private final String text;

	FailReason(String id, String text) {
		this.id = id;
		this.text = text;
	}

	/** 翻译键后缀，见 {@code hud.turbomc.path.fail.<id>}。 */
	public String id() {
		return id;
	}

	/** 日志与远程快照用的中文原文。 */
	public String text() {
		return text;
	}
}

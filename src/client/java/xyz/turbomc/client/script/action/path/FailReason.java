package xyz.turbomc.client.script.action.path;

/** 寻路会话终止原因：日志用 text()（中文原文），HUD 用 id() 拼翻译键 hud.turbomc.path.fail.<id>。 */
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

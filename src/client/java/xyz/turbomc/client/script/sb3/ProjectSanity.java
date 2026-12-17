package xyz.turbomc.client.script.sb3;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 载入前工程结构校验：把 scratch-vm 在 Rhino 下会报成无关错误（造型为空/JSON 语法）或静默死循环（next 链成环）的缺陷，换成玩家能行动的语言键+参数；宁可漏报不误伤。 */
public final class ProjectSanity {
	/** project.json 不是合法 JSON（含缺少 targets）。 */
	public static final String KEY_BAD_JSON = "status.turbomc.detail.bad_project_json";
	/** 某个 target 没有任何造型。 */
	public static final String KEY_MISSING_COSTUME = "status.turbomc.detail.missing_costume";
	/** 积木链里存在环：next 顺着走会回到自己。 */
	public static final String KEY_CYCLIC_BLOCKS = "status.turbomc.detail.cyclic_blocks";

	/** 校验结论：{@code key} 是语言键，{@code args} 是插值参数。 */
	public record Problem(String key, Object... args) {
	}

	private ProjectSanity() {
	}

	/**
	 * 检查工程能否安全交给 VM。
	 *
	 * @return {@code null} 表示没发现问题；否则返回可直接展示的原因
	 */
	public static Problem check(String projectJson) {
		if (projectJson == null || projectJson.isBlank()) {
			return new Problem(KEY_BAD_JSON, "内容为空");
		}
		JsonObject root;
		try {
			JsonElement parsed = JsonParser.parseString(projectJson);
			if (!parsed.isJsonObject()) {
				return new Problem(KEY_BAD_JSON, "根节点不是对象");
			}
			root = parsed.getAsJsonObject();
		} catch (RuntimeException e) {
			return new Problem(KEY_BAD_JSON, brief(e.getMessage()));
		}

		JsonElement targets = root.get("targets");
		if (targets == null || !targets.isJsonArray() || targets.getAsJsonArray().isEmpty()) {
			return new Problem(KEY_BAD_JSON, "缺少 targets");
		}
		JsonArray list = targets.getAsJsonArray();
		for (JsonElement element : list) {
			if (!element.isJsonObject()) {
				continue;
			}
			JsonObject target = element.getAsJsonObject();
			JsonElement costumes = target.get("costumes");
			boolean empty = costumes == null || !costumes.isJsonArray()
					|| costumes.getAsJsonArray().isEmpty();
			if (empty) {
				return new Problem(KEY_MISSING_COSTUME, nameOf(target));
			}
			String cycle = firstCycle(target.get("blocks"));
			if (cycle != null) {
				return new Problem(KEY_CYCLIC_BLOCKS, cycle);
			}
		}
		return null;
	}

	/** 找 next 链环（三色标记 O(n)）：编辑器画不出环，只可能来自手改/第三方/损坏；有环返回环上某块 opcode，否则 null。 */
	private static String firstCycle(JsonElement blocksElement) {
		if (blocksElement == null || !blocksElement.isJsonObject()) {
			return null;
		}
		JsonObject blocks = blocksElement.getAsJsonObject();
		Map<String, Integer> state = new HashMap<>();
		for (String start : blocks.keySet()) {
			String current = start;
			List<String> path = new ArrayList<>();
			while (current != null) {
				Integer seen = state.get(current);
				if (seen != null) {
					if (seen == 1) {
						return opcodeOf(blocks, current);
					}
					break;
				}
				state.put(current, 1);
				path.add(current);
				JsonElement block = blocks.get(current);
				if (block == null || !block.isJsonObject()) {
					break;
				}
				JsonElement next = block.getAsJsonObject().get("next");
				current = next == null || next.isJsonNull() ? null : next.getAsString();
			}
			for (String done : path) {
				state.put(done, 2);
			}
		}
		return null;
	}

	/** 环上报的是 opcode 而不是块 id：id 是随机串，对玩家没有意义。 */
	private static String opcodeOf(JsonObject blocks, String id) {
		JsonElement block = blocks.get(id);
		if (block != null && block.isJsonObject()) {
			JsonElement opcode = block.getAsJsonObject().get("opcode");
			if (opcode != null && !opcode.isJsonNull() && !opcode.getAsString().isBlank()) {
				return opcode.getAsString();
			}
		}
		return id;
	}

	/** target 的显示名：角色名对玩家最有意义，缺失时退回「某个角色」。 */
	private static String nameOf(JsonObject target) {
		JsonElement name = target.get("name");
		if (name != null && !name.isJsonNull() && !name.getAsString().isBlank()) {
			return name.getAsString();
		}
		return "（未命名角色）";
	}

	/** 异常信息可能很长，塞进 HUD 会把状态行挤爆。 */
	private static String brief(String message) {
		if (message == null || message.isBlank()) {
			return "格式错误";
		}
		String flat = message.replace('\n', ' ').strip();
		return flat.length() <= 60 ? flat : flat.substring(0, 60) + "…";
	}
}

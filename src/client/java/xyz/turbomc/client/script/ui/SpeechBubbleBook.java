package xyz.turbomc.client.script.ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 「说/思考」气泡簿记：到期删除并记录 usageId 到 retired，防止 VM 持续上报同一句导致「删掉即复活」；纯状态机可单测。 */
final class SpeechBubbleBook {
	/** 记住多少个已播完的 usageId。VM 只会报当前这一句，留几十个足够，且不会无限涨。 */
	private static final int MAX_RETIRED = 64;

	/** 一句停留多久。可热改：配置项从设置界面改完，下一次判定立刻按新值走。 */
	private volatile long holdMs;
	/** 角色名 → 当前气泡。scratch-vm 里气泡按 target 存，同一角色只会有一条。 */
	private final Map<String, Bubble> current = new LinkedHashMap<>();
	/** 已经播完（或已被新的覆盖）的 usageId，用于判定「不该复活」。 */
	private final Set<String> retired = new LinkedHashSet<>();

	/** 显示内容版本号：说话、过期、清空时自增；用于让 {@link #view} 复用上一次结果。 */
	private int version;
	/** 上一次渲染视图的缓存，配合 {@link #version} 与 limit 判定是否可复用。 */
	private View cachedView;
	private int cachedVersion = -1;
	private int cachedLimit = -1;

	SpeechBubbleBook(long holdMs) {
		this.holdMs = holdMs;
	}

	/**
	 * 改停留时长（毫秒）。
	 *
	 * <p>已经在显示的气泡不会因此立即消失或续命：到期判定用的是「登记时刻 + 当前 holdMs」，
	 * 调短后下一次 {@link #expire(long)} 就会收掉超时的那些，符合「改完立刻生效」的预期。</p>
	 */
	void setHoldMs(long holdMs) {
		this.holdMs = Math.max(1L, holdMs);
	}

	/** 显示单位：一行「角色名：内容」。 */
	record Bubble(String name, String text, boolean think, String usageId, long updatedAt) {
	}

	/** 整块清空：离开世界 / 总开关关闭时用，连记忆一起丢。 */
	void clear() {
		current.clear();
		retired.clear();
		version++;
	}

	/**
	 * 登记 VM 上报的一句中。
	 *
	 * <p>三种情况什么都不做：名字或内容为空（VM 停止说话时会把 text 置空）、
	 * 这个 usageId 已经播完、以及该角色当前显示的就是这一句（每帧都会重复上报）。</p>
	 */
	void poll(String name, String text, boolean think, String usageId, long now) {
		if (name == null || name.isEmpty() || text == null || text.isEmpty()) {
			return;
		}
		if (usageId != null && retired.contains(usageId)) {
			return;
		}
		Bubble existing = current.get(name);
		if (existing != null && existing.usageId().equals(usageId)) {
			return;
		}
		if (existing != null) {
			// 被新的一句顶掉：旧 id 同样不该再回来
			retire(existing.usageId());
		}
		current.put(name, new Bubble(name, text, think, usageId, now));
		version++;
	}

	/** 到点的气泡移除，并记住它的 usageId，避免下一帧被重新登记。 */
	void expire(long now) {
		Iterator<Map.Entry<String, Bubble>> it = current.entrySet().iterator();
		while (it.hasNext()) {
			Bubble bubble = it.next().getValue();
			if (now - bubble.updatedAt() > holdMs) {
				it.remove();
				retire(bubble.usageId());
				version++;
			}
		}
	}

	/** 当前气泡快照，按登记顺序返回。 */
	List<Bubble> snapshot() {
		return new ArrayList<>(current.values());
	}

	/** 渲染视图：显示哪几条（旧的在前面）、还有几条被挤掉。 */
	record View(List<Bubble> shown, int hidden) {
	}

	/** 按「新的优先」取最多 limit 条并返回被挤掉数量（稳定排序，同 tick 最早登记先被挤掉）；hidden 让玩家知道还有角色说过话。 */
	View view(int limit) {
		int cap = Math.max(1, limit);
		// 绝大多数帧里内容没变：直接复用上一次结果，避免每帧复制 + 排序 + 再复制
		if (cachedView != null && cachedVersion == version && cachedLimit == cap) {
			return cachedView;
		}
		List<Bubble> ordered = snapshot();
		ordered.sort(Comparator.comparingLong(Bubble::updatedAt));
		if (ordered.size() <= cap) {
			cachedView = new View(List.copyOf(ordered), 0);
		} else {
			List<Bubble> shown = new ArrayList<>(ordered.subList(ordered.size() - cap, ordered.size()));
			cachedView = new View(List.copyOf(shown), ordered.size() - cap);
		}
		cachedVersion = version;
		cachedLimit = cap;
		return cachedView;
	}

	int size() {
		return current.size();
	}

	private void retire(String usageId) {
		if (usageId == null || usageId.isEmpty()) {
			return;
		}
		if (retired.add(usageId) && retired.size() > MAX_RETIRED) {
			Iterator<String> it = retired.iterator();
			it.next();
			it.remove();
		}
	}
}

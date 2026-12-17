package xyz.turbomc.client.config;

/** 「走向」的 A* 搜索强度档位：实际预算 = clamp(距离 × 每格预算, 128, 5000)，调小易撞顶返回半截路，调大增加单帧规划耗时。 */
public enum PathEffort {
	/** 轻量：近距离够用，复杂地形容易撞顶转成分段接近。 */
	LIGHT(20),
	/** 中度：复杂地形开始能一次算通。 */
	NORMAL(40),
	/** 重度：复杂地形一次算通，代价是单帧规划耗时上升（5000 上限下最坏二三十毫秒）。 */
	HEAVY(60);

	private final int budgetPerBlock;

	PathEffort(int budgetPerBlock) {
		this.budgetPerBlock = budgetPerBlock;
	}

	/** 每格目标距离分配多少个 A\* 节点预算。 */
	public int budgetPerBlock() {
		return budgetPerBlock;
	}
}

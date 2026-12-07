package xyz.turbomc.client.config;

/**
 * 「走向」的 A\* 搜索强度档位，映射到「每格节点预算」。
 *
 * <p>为什么做成档位而不是直接暴露数字：{@code PathNodeNavigator} 的预算决定
 * 「一次搜索最多展开多少节点」。它只是<b>上限</b>，不是搜索范围（范围由
 * {@code PathPlanner} 的覆盖半径单独决定），也不是实际消耗——简单地形十几个节点
 * 就能走通，只有绕行、多层、水域这类地形才会逼近上限。调小会在复杂地形撞顶并
 * 静默返回半截路，调大则单帧规划耗时上升；这个取舍对使用者是抽象的，给三档即可。</p>
 *
 * <p>档位与 {@code PathPlanner} 里的 {@code BUDGET_MIN}/{@code BUDGET_MAX} 一起生效：
 * 实际预算 = {@code clamp(距离 × 系数, 128, 5000)}。上限 5000 时重度 60 在约 84 格处
 * 封顶、中度 40 在约 125 格处封顶——再远，高档位与低档位的实际算力等价，
 * 区别只剩数字本身。</p>
 */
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

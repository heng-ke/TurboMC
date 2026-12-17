package xyz.turbomc.client.script.action.path;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.ai.pathing.LandPathNodeMaker;
import net.minecraft.entity.ai.pathing.Path;
import net.minecraft.entity.ai.pathing.PathNode;
import net.minecraft.entity.ai.pathing.PathNodeNavigator;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.script.runtime.FoldedLog;
import xyz.turbomc.client.script.runtime.PerfProbe;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import xyz.turbomc.TurboLog;

/** 用原版僵尸 A* 规划路线（直接调 PathNodeNavigator，绕开 MobNavigation 的隐式状态）；够不到时给出半截路；节点预算 = clamp(距离 × 每格预算, 128, 5000)。 */
public final class PathPlanner {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/script");

	// 目标上限与到达容差见 TurboMCConfig#pathMaxDistance() / #pathAccuracy()。
	// 上限在配置侧钳制到 32–192：客户端视距 16 区块 = 256 格，再远基本超出服务端视距。

	/** 覆盖半径 = 目标距离 × SPAN_PER_BLOCK + 余量，并作为 A* 代价上限与 ChunkCache 半径（三者必须一致，否则剪断路径或穿墙）。 */
	private static final double SPAN_PER_BLOCK = 2.5;
	private static final int SPAN_MARGIN = 32;
	private static final int SPAN_MIN = 48;
	private static final int SPAN_MAX = 200;
	/**
	 * 节点预算 = 距离 × {@code pathBudgetPerBlock()}，clamp 到 [128, 5000]。
	 *
	 * <p>每格预算来自配置里的搜索强度档位（默认 60）。下限 128 保证近距离直线不会
	 * 撞顶；上限 5000 是「还能接受一次二三十毫秒」的经验值，再高单帧规划就不可控了。</p>
	 */
	private static final int BUDGET_MIN = 128;
	/**
	 * 预算上限。3000 曾经是「单帧可控」的经验线；调到 5000 是有意的：
	 * 重度档 60/格 在 84 格内都能拿到真实增量，代价是中距离复杂地形可能出现
	 * 20–30 ms 的单次规划。规划不是每 tick 跑（见 {@code PathFollower} 的重算时机），
	 * 所以代价是一次偶发顿挫，不是持续掉帧。
	 */
	private static final int BUDGET_MAX = 5000;
	/** 单帧预算告警线：超过它说明这一帧会明显掉帧，需要复核参数。 */
	private static final long SLOW_PLAN_MS = 15L;
	/** 「目标区块未加载」的折叠窗口：挖矿时反复触发，按区块去重后每 5 秒最多一条。 */
	private static final long NO_LOAD_WINDOW_MS = 5_000L;
	/** 慢规划的折叠窗口：与 PerfProbe 的 30 秒汇总窗口对齐，避免两处节奏不一致。 */
	private static final long SLOW_WINDOW_MS = 30_000L;
	/** 失败类提示（无解 / 目标太远 / 未迈出一步）的折叠窗口。 */
	private static final long FAIL_WINDOW_MS = 5_000L;

	private static ZombieEntity phantom;
	private static World phantomWorld;
	private static LandPathNodeMaker nodeMaker;
	private static PathNodeNavigator navigator;
	private static int navigatorBudget = -1;

	private PathPlanner() {
	}

	/** 断开静态 ClientWorld 引用（避免旧世界无法 GC）；必须在会话 abort 之后调用，否则收尾会读到 null。 */
	public static void reset() {
		if (phantom != null) {
			phantom.discard();
		}
		phantom = null;
		phantomWorld = null;
		nodeMaker = null;
		navigator = null;
		navigatorBudget = -1;
	}

	/** 一次规划结果：reached=false 表示半截路（可走，走到终点后以新起点续算），调用方不可误判为到达。 */
	public record Plan(List<BlockPos> nodes, boolean reached) {
	}

	/**
	 * 一次规划的尝试结果：成功时 {@code plan} 非空，失败时 {@code reason} 说明原因。
	 *
	 * <p>不把 reason 塞进 {@link Plan} 里，是为了不动 {@code plan()} 的返回契约
	 * （{@code null} 表示走不了），既有调用方与单测都不用改。</p>
	 */
	public record Attempt(Plan plan, FailReason reason) {
		static Attempt ok(Plan plan) {
			return new Attempt(plan, null);
		}

		static Attempt fail(FailReason reason) {
			return new Attempt(null, reason);
		}

		public boolean failed() {
			return plan == null;
		}
	}

	/**
	 * 规划一条路线（兼容入口，等价于 {@link #planOrReason} 取 {@code plan}）。
	 *
	 * <p>返回 {@code null} 表示这一段完全走不了：目标区块未加载、超过配置的最远目标距离（默认 128 格）、
	 * A\* 无解、半截路只有一个节点（一步都没迈出去），或路径经过未加载区块。
	 * 只是「够不到目标但能往前走」时返回 {@code reached=false} 的 {@link Plan}。</p>
	 */
	public static Plan plan(World world, ClientPlayerEntity player, BlockPos target) {
		return planOrReason(world, player, target).plan();
	}

	/**
	 * 同 {@link #plan}，但失败时带出 {@link FailReason}，供 HUD 与脚本说明「为什么没走成」。
	 */
	public static Attempt planOrReason(World world, ClientPlayerEntity player, BlockPos target) {
		TurboMCConfig config = TurboMCConfig.get();
		if (!world.isChunkLoaded(target)) {
			FoldedLog.warn(LOG, "path.noload:" + chunkKey(target), NO_LOAD_WINDOW_MS,
					TurboLog.TAG + "[path] 目标区块未加载 ({}, {}, {})",
					target.getX(), target.getY(), target.getZ());
			return Attempt.fail(FailReason.CHUNK_UNLOADED);
		}
		Vec3d center = Vec3d.ofCenter(target);
		double distance = PathMath.horizontal(player.getX(), player.getZ(), center.x, center.z);
		int maxDistance = config.pathMaxDistance();
		if (distance > maxDistance) {
			FoldedLog.warn(LOG, "path.toofar", FAIL_WINDOW_MS,
					TurboLog.TAG + "[path] 目标太远 {} 格（上限 {}）", (int) distance, maxDistance);
			return Attempt.fail(FailReason.TOO_FAR);
		}

		ZombieEntity mob = phantom(world, player);
		if (mob == null) {
			return Attempt.fail(FailReason.NO_ANCHOR);
		}
		explainTarget(world, target);

		int span = MathHelper.clamp(
				(int) Math.ceil(distance * SPAN_PER_BLOCK) + SPAN_MARGIN, SPAN_MIN, SPAN_MAX);
		BlockPos base = player.getBlockPos();
		ChunkCache cache = new ChunkCache(world,
				base.add(-span, -span, -span),
				base.add(span, span, span));

		if (nodeMaker == null) {
			nodeMaker = new LandPathNodeMaker();
			nodeMaker.setCanSwim(true);            // 玩家会游泳；关掉它会把水域判成不可通行
			nodeMaker.setCanWalkOverFences(false); // 玩家翻不过栅栏，与原版一致
		}
		int budget = MathHelper.clamp(
				(int) (distance * config.pathBudgetPerBlock()), BUDGET_MIN, BUDGET_MAX);
		if (navigator == null) {
			navigator = new PathNodeNavigator(nodeMaker, budget);
			navigatorBudget = budget;
		} else if (navigatorBudget != budget) {
			navigator.setRange(budget);
			navigatorBudget = budget;
		}

		long start = System.nanoTime();
		Path path;
		try {
			// span 同时是「节点离起点的欧氏距离上限」与「累计路径代价上限」，
			// 也是 ChunkCache 的覆盖半径——三者必须一致，否则不是剪断路径，就是探出缓存穿墙。
			path = navigator.findPathToAny(cache, mob, Set.of(target),
					(float) span, config.pathAccuracy(), 1.0f);
		} catch (RuntimeException e) {
			FoldedLog.warn(LOG, "path.plan_error", FAIL_WINDOW_MS,
					TurboLog.TAG + "[path] 规划抛异常：{}", e.toString());
			return Attempt.fail(FailReason.PLAN_ERROR);
		}
		long ms = (System.nanoTime() - start) / 1_000_000L;
		PerfProbe.end("path.plan", start);

		if (path == null) {
			FoldedLog.warn(LOG, "path.nopath", FAIL_WINDOW_MS,
					TurboLog.TAG + "[path] 无解：目标 ({}, {}, {})，距离 {} 格，耗时 {} ms",
					target.getX(), target.getY(), target.getZ(), (int) distance, ms);
			return Attempt.fail(FailReason.NO_PATH);
		}
		boolean reached = path.reachesTarget();
		if (!reached) {
			// 半截路照走：它通常是预算/代价上限剪断，或目标暂时不可达（隔着墙、还在更远的一段）。
			// 走到它停下的那一格，起点就前移了，下一段的搜索半径也随之变小。
			// 挖矿时「走到石头前停一段」是常态，不是异常——明细降到 debug。
			PathNode endNode = path.getEnd();
			BlockPos end = endNode == null ? null : new BlockPos(endNode.x, endNode.y, endNode.z);
			LOG.debug(TurboLog.TAG + "[path] 半截路：节点 {}/预算 {}，停在 {}（离目标 {} 格），覆盖/代价上限 {}，耗时 {} ms —— 先走这一段",
					path.getLength(), budget, end, (int) Math.round(distanceTo(end, target)),
					span, ms);
		}

		List<BlockPos> nodes = toNodes(path);
		if (nodes.isEmpty()) {
			return Attempt.fail(FailReason.NO_PATH);
		}
		// 半截且一步都没迈出去：再算一遍还是同一格，直接判无解，别让调用方空转
		if (!reached && nodes.size() <= 1) {
			FoldedLog.warn(LOG, "path.noprogress", FAIL_WINDOW_MS,
					TurboLog.TAG + "[path] 半截路只有起点一个节点，视为无解");
			return Attempt.fail(FailReason.NO_PROGRESS);
		}
		if (!chunksLoaded(world, nodes)) {
			return Attempt.fail(FailReason.CHUNK_UNLOADED);
		}
		if (ms >= SLOW_PLAN_MS) {
			FoldedLog.warn(LOG, "path.slow", SLOW_WINDOW_MS,
					TurboLog.TAG + "[path] 规划耗时 {} ms（距离 {} 格，覆盖半径 {}，预算 {}），这一帧可能掉帧",
					ms, (int) distance, span, budget);
		}
		LOG.debug(TurboLog.TAG + "[path] 规划 {} ms / 节点 {} / 预算 {} / 终点 {} / 完整 {}",
				ms, nodes.size(), budget, nodes.get(nodes.size() - 1), reached);
		return Attempt.ok(new Plan(nodes, reached));
	}

	private static ZombieEntity phantom(World world, ClientPlayerEntity player) {
		if (phantom == null || phantomWorld != world) {
			if (phantom != null) {
				phantom.discard();
			}
			phantom = EntityType.ZOMBIE.create(world, SpawnReason.MOB_SUMMONED);
			if (phantom == null) {
				// create 若返回 null（注册表或客户端世界限制），退回直接构造
				phantom = new ZombieEntity(world);
			}
			phantomWorld = world;
			if (phantom != null) {
				// 不进世界、不 tick：只被 PathNodeMaker 读尺寸与位置
				phantom.setSilent(true);
			}
		}
		if (phantom == null) {
			LOG.warn(TurboLog.TAG + "[path] 无法创建寻路锚点实体，本次放弃");
			return null;
		}
		phantom.refreshPositionAndAngles(player.getX(), player.getY(), player.getZ(), player.getYaw(), 0f);
		return phantom;
	}

	/** 目标格明显不适合站立时只记日志不改目标（PathNodeNavigator 无向下吸附；pathAccuracy 默认 0，y 偏 1 格仍可能算命中）。 */
	private static void explainTarget(World world, BlockPos target) {
		// 挖矿时目标常是矿块本身（不可站立），这条几乎是每段规划都会命中；
		// 默认级别下不必为此付三次碰撞形状查询的代价。
		if (!LOG.isDebugEnabled()) {
			return;
		}
		BlockPos up = target.up();
		BlockPos down = target.down();
		boolean feetFree = world.getBlockState(target).getCollisionShape(world, target).isEmpty();
		boolean headFree = world.getBlockState(up).getCollisionShape(world, up).isEmpty();
		boolean floorSolid = !world.getBlockState(down).getCollisionShape(world, down).isEmpty();
		if (feetFree && headFree && floorSolid) {
			return;
		}
		String hint;
		if (!feetFree) {
			// 本格是实心方块：人是站在它「上面」的，站立格在 y+1
			hint = "本格被方块占据，站立格应为 y=" + (target.getY() + 1);
		} else if (!headFree) {
			hint = "上方一格被占据，头顶不够高";
		} else {
			hint = "脚下没有方块，人会直接掉下去";
		}
		LOG.debug(TurboLog.TAG + "[path] 目标格 ({}, {}, {}) 不是可站立位置：{}（本格空={} 上方空={} 脚下实心={}）",
				target.getX(), target.getY(), target.getZ(), hint, feetFree, headFree, floorSolid);
	}

	/** 路径节点转 BlockPos：跳过空节点与相邻重复项（同一格连续出现只保留一个）。 */
	private static List<BlockPos> toNodes(Path path) {
		List<BlockPos> nodes = new ArrayList<>(path.getLength());
		BlockPos last = null;
		for (int i = 0; i < path.getLength(); i++) {
			BlockPos pos = path.getNodePos(i);
			if (pos == null || pos.equals(last)) {
				continue;
			}
			nodes.add(pos);
			last = pos;
		}
		return nodes;
	}

	/** 客户端把未加载区块当空气，路径会直接穿墙，必须逐节点复核。 */
	private static boolean chunksLoaded(World world, List<BlockPos> nodes) {
		for (int i = 0; i < nodes.size(); i++) {
			if (!world.isChunkLoaded(nodes.get(i))) {
				LOG.debug(TurboLog.TAG + "[path] 路径节点 {} 落在未加载区块 {}", i, nodes.get(i));
				return false;
			}
		}
		return true;
	}

	/** 折叠键里的坐标量化：精确坐标是连续值，直接用会让 key 空间无限增长。 */
	static String chunkKey(BlockPos pos) {
		return (pos.getX() >> 4) + "," + (pos.getZ() >> 4);
	}

	/** 两个方块中心的 3D 距离，只用于日志；任一为空时返回 -1。 */
	private static double distanceTo(BlockPos a, BlockPos b) {
		if (a == null || b == null) {
			return -1d;
		}
		double dx = a.getX() - b.getX();
		double dy = a.getY() - b.getY();
		double dz = a.getZ() - b.getZ();
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}

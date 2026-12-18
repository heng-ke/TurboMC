package xyz.turbomc.client.script.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import xyz.turbomc.client.script.action.HudQueries;
import xyz.turbomc.client.script.action.InputKeys;
import xyz.turbomc.client.script.action.ScreenActions;
import xyz.turbomc.client.script.action.Snapshots;
import xyz.turbomc.client.script.action.WorldQueries;
import xyz.turbomc.client.script.action.path.PathFollower;
import xyz.turbomc.client.script.ai.AiService;
import xyz.turbomc.client.script.runtime.ChatState;
import xyz.turbomc.client.script.runtime.TriggerDispatcher;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** 每 tick 采集状态并序列化为 JSON 快照推给浏览器：reporter 同步求值必须读本地缓存；tick 同时是浏览器侧时钟；只保留 reporter 需要的字段。 */
public final class SnapshotPublisher {
	/** 快照序号：只增不减，浏览器侧用它判断陈旧与计时。 */
	private long tick;

	/** 分块缓存按数据源版本号判断是否重建（chat.history / ai 回复远慢于 20 Hz）；缓存中的 JsonArray/JsonObject 跨帧共享，调用方不得修改。 */
	private int cachedChatVersion = -1;
	private JsonArray cachedChatHistory;
	private long cachedAiVersion = -1;
	private JsonObject cachedAi;

	/**
	 * 采集一帧。
	 *
	 * @param client 客户端实例，调用方保证在主线程
	 * @return 快照对象；调用方负责序列化与发送
	 */
	public JsonObject capture(MinecraftClient client) {
		JsonObject snap = new JsonObject();
		snap.addProperty("t", RemoteProtocol.T_SNAP);
		// 快照 schema 版本：扩展侧用它判断「客户端是不是旧的」。
		// 加字段必须 +1——否则旧客户端缺字段时，表现是「积木恒为假/为空」，从日志里看不出来。
		snap.addProperty("schema", RemoteProtocol.SNAPSHOT_SCHEMA);
		snap.addProperty("tick", ++tick);

		ClientPlayerEntity player = client.player;
		if (player == null || client.world == null) {
			snap.addProperty("inWorld", false);
			snap.addProperty("paused", false);
			return snap;
		}

		snap.addProperty("inWorld", true);
		// 「暂停」只发生在单机打开暂停菜单时；此时值不变，浏览器侧据此判断脚本该不该推进
		snap.addProperty("paused", client.isPaused());

		// 坐标取自分量 getter：getX/getY/getZ 是当前映射下唯一稳定的取值入口
		snap.addProperty("x", round(player.getX()));
		snap.addProperty("y", round(player.getY()));
		snap.addProperty("z", round(player.getZ()));
		snap.addProperty("yaw", round(player.getYaw()));
		snap.addProperty("pitch", round(player.getPitch()));

		Vec3d velocity = player.getVelocity();
		snap.addProperty("vx", round(velocity.x));
		snap.addProperty("vy", round(velocity.y));
		snap.addProperty("vz", round(velocity.z));

		snap.addProperty("hp", round(player.getHealth()));
		snap.addProperty("maxHp", round(player.getMaxHealth()));
		snap.addProperty("food", player.getHungerManager().getFoodLevel());
		snap.addProperty("air", player.getAir());

		snap.addProperty("xp", round(player.experienceProgress));
		snap.addProperty("xpLevel", player.experienceLevel);

		snap.addProperty("dim", client.world.getRegistryKey().getValue().toString());
		snap.addProperty("dayTime", client.world.getTimeOfDay());
		snap.addProperty("raining", client.world.isRaining());
		snap.addProperty("thundering", client.world.isThundering());

		// 与「当打开界面」帽子共用同一套三档归类，避免两边给出不同的 screen 值
		snap.addProperty("screen", client.currentScreen == null
				? "none"
				: TriggerDispatcher.screenKind(client.currentScreen));

		snap.addProperty("slot", player.getInventory().getSelectedSlot());
		snap.add("hand", hand(player.getMainHandStack()));
		snap.add("aim", aim(client));

		// 状态类读数
		// 都是「此刻的物理状态」，只能每 tick 采；字段名与扩展侧 READERS 一一对应。
		// 注意：能从这里推出的东西不要再单列（例如 frontBlock 直接用 aim.block）
		snap.addProperty("onGround", player.isOnGround());
		snap.addProperty("isDay", client.world.isDay());
		snap.addProperty("inWater", player.isTouchingWater());
		snap.addProperty("inLava", player.isInLava());
		snap.addProperty("biome", client.world.getBiome(player.getBlockPos())
				.getKey().map(key -> key.getValue().toString()).orElse(""));
		snap.addProperty("below", Registries.BLOCK.getId(
				client.world.getBlockState(player.getBlockPos().down()).getBlock()).toString());
		snap.add("mining", mining(client));
		snap.add("mouse", mouse(client));
		snap.addProperty("ping", ping(client));

		// 背包与打开的界面：脚本高频读「有几个 X」「第一格在哪」「这格是什么」。
		// 只列非空槽位——41 格里通常只有十来件东西，空槽既费体积又不好遍历。
		// {@code ui} 为 null 表示没有可装槽位的界面（含「只是打开了背包」之外的一切情况）
		snap.add("inv", WorldQueries.inventoryArray(client));
		JsonObject ui = WorldQueries.screenSnapshot(client);
		snap.add("ui", ui == null ? JsonNull.INSTANCE : ui);

		// 界面控件树：与上面的 {@code ui}（槽位）并列但不同源——{@code ui} 来自
		// {@code ScreenHandler}，{@code gui} 来自 {@code Screen.children()}。
		// 两者判据也不同：暂停菜单、聊天界面有控件但没有槽位，所以这里只认
		// {@code currentScreen != null}，不能借 ui 的空值来代替。
		// 每帧重建而不缓存：输入框内容、按钮启用状态都会变，缓存会让
		// 「控件字段」读到上一帧的旧文本，而这种偏差没有报错、只会悄悄点错。
		JsonObject gui = ScreenActions.guiObject(client);
		snap.add("gui", gui == null ? JsonNull.INSTANCE : gui);

		// 三个「整体快照」积木的数据源。与上面那些扁平字段有重叠，但重叠的是设计：
		// 扁平字段给高频读数用（省一次解析），这三个对象给「整包喂给 JSON 积木」用
		snap.add("me", WorldQueries.playerSnapshot(client));
		snap.add("worldInfo", WorldQueries.worldSnapshot(client));
		snap.add("players", WorldQueries.playersSnapshot(client));

		// 侧边记分板：服务器把倒计时/金币/阶段写在 sidebar 上，文本层可直接读。
		// 图形化面板（地图画、隐形实体）不在覆盖范围内，读不到时 title 与 lines 为空。
		snap.add("scoreboard", WorldQueries.scoreboardSnapshot(client));

		// 屏幕 HUD：标题 / 动作栏 / Boss 栏 / Tab 页眉页脚。
		// 与 scoreboard 同理只读数据层；第三方模组自绘的 HUD 不在此列。
		snap.add("hud", HudQueries.hudSnapshot(client));

		// 聊天与 AI：reporter 同步求值，只能读快照。
		// history 是环形缓冲的拷贝（最多 ChatState.CAPACITY 条），last 就是最新一条
		JsonObject chat = new JsonObject();
		chat.addProperty("last", ChatState.last());
		chat.add("history", chatHistory());
		snap.add("chat", chat);

		// AI 会话回复：session → 最后一条回复。远程模式下 AI 在游戏侧跑，
		// 浏览器拿不到结果，只能靠这份表同步查
		snap.add("ai", aiReplies());

		// 走向终态：远程模式下「上次走向 [结果]？」必须与游戏内读到同一份数据，
		// 否则调试环境与实机就会分叉——那正是最难查的一类问题。
		// result 为空串表示从未走过或正在走（积木对四档都判 false）。
		JsonObject path = new JsonObject();
		path.addProperty("result", PathFollower.lastResult());
		net.minecraft.util.math.BlockPos lastTarget = PathFollower.lastTarget();
		if (lastTarget != null) {
			JsonObject target = new JsonObject();
			target.addProperty("x", lastTarget.getX());
			target.addProperty("y", lastTarget.getY());
			target.addProperty("z", lastTarget.getZ());
			path.add("target", target);
		}
		snap.add("path", path);

		addEntities(client, snap);
		return snap;
	}

	/** chat.history 的缓存视图：ChatState 收到新消息（或清空）时才重建。 */
	private JsonArray chatHistory() {
		int version = ChatState.version();
		if (cachedChatHistory == null || version != cachedChatVersion) {
			JsonArray arr = new JsonArray();
			for (String message : ChatState.history(ChatState.CAPACITY)) {
				arr.add(message);
			}
			cachedChatHistory = arr;
			cachedChatVersion = version;
		}
		return cachedChatHistory;
	}

	/** ai 回复表的缓存视图：会话出结论 / 失效 / 清空时才重建。 */
	private JsonObject aiReplies() {
		long version = AiService.get().version();
		if (cachedAi == null || version != cachedAiVersion) {
			JsonObject obj = new JsonObject();
			AiService.get().replies().forEach(obj::addProperty);
			cachedAi = obj;
			cachedAiVersion = version;
		}
		return cachedAi;
	}

	/** 快照里最多带多少个附近实体：再多就是刷怪塔场景，每 tick 十几 KB 不值当。 */
	private static final int ENTITY_LIMIT = 64;
	/** 快照的实体搜索半径（盒范围，与游戏内「附近实体」同一取法）。 */
	private static final double ENTITY_RADIUS = 32;

	/** 附近实体按距离升序最多 ENTITY_LIMIT 条：用容量 K 堆先按平方距离取最近 K 个再构建条目；同距离按实体 id 升序保证次序稳定。 */
	private static void addEntities(MinecraftClient client, JsonObject snap) {
		ClientPlayerEntity player = client.player;
		List<Entity> found = client.world.getOtherEntities(player,
				player.getBoundingBox().expand(ENTITY_RADIUS));
		// 死亡但尚未移除的实体会让结果抖动，游戏内的两个统计都只认存活
		List<Entity> alive = new ArrayList<>(found.size());
		for (Entity entity : found) {
			if (entity.isAlive()) {
				alive.add(entity);
			}
		}
		// 排序键：平方距离（省掉每次比较的开方）+ id（同距离时次序确定）
		Comparator<Entity> byDistance = Comparator
				.comparingDouble((Entity entity) -> player.squaredDistanceTo(entity))
				.thenComparingInt(Entity::getId);
		List<Entity> chosen = topK(alive, ENTITY_LIMIT, byDistance);
		JsonArray ents = new JsonArray();
		JsonArray hostile = new JsonArray();
		for (Entity entity : chosen) {
			Snapshots.Entity entry = WorldQueries.entityEntry(player, entity);
			ents.add(Snapshots.entityObject(entry));
			if (entity instanceof net.minecraft.entity.mob.Monster) {
				hostile.add(entry.uuid());
			}
		}
		snap.add("ents", ents);
		snap.add("hostile", hostile);
	}

	/** 取 order 自然次序最靠前的 k 个元素并升序返回（O(n log k) 堆实现）；单独抽出以便脱离世界单测。 */
	static <T> List<T> topK(Iterable<T> source, int k, Comparator<T> order) {
		int capacity = Math.max(1, k);
		PriorityQueue<T> heap = new PriorityQueue<>(capacity, order.reversed());
		for (T item : source) {
			if (heap.size() < capacity) {
				heap.add(item);
			} else if (order.compare(item, heap.peek()) < 0) {
				heap.poll();
				heap.add(item);
			}
		}
		List<T> kept = new ArrayList<>(heap);
		kept.sort(order);
		return kept;
	}

	/** 挖掘状态：{@code progress} 为 -1 表示没在挖（与「挖了 0%」不是一回事）。 */
	private static JsonObject mining(MinecraftClient client) {
		JsonObject mining = new JsonObject();
		boolean breaking = client.interactionManager != null && client.interactionManager.isBreakingBlock();
		mining.addProperty("active", breaking);
		// 底层只有 0–9 十档，与原版渲染裂纹同一精度
		mining.addProperty("progress", breaking
				? Math.min(100L, Math.max(0L, client.interactionManager.getBlockBreakingProgress() * 100L / 9L))
				: -1);
		return mining;
	}

	/**
	 * 三个鼠标键的物理状态。
	 *
	 * <p>只采菜单里存在的三档（左/右/中）；「任意键」由扩展侧三选一合并，
	 * 不在这里多存一份。</p>
	 */
	private static JsonObject mouse(MinecraftClient client) {
		JsonObject mouse = new JsonObject();
		mouse.addProperty("left", InputKeys.isMouseDown(client, "left"));
		mouse.addProperty("right", InputKeys.isMouseDown(client, "right"));
		mouse.addProperty("middle", InputKeys.isMouseDown(client, "middle"));
		return mouse;
	}

	/** 与服务端之间的延迟（毫秒）。单人游戏为 0。 */
	private static double ping(MinecraftClient client) {
		if (client.player == null || client.getNetworkHandler() == null) {
			return 0;
		}
		var entry = client.getNetworkHandler().getPlayerListEntry(client.player.getUuid());
		return entry == null ? 0 : entry.getLatency();
	}

	/**
	 * 手持物品：{@code slot} 只有槽位号，「手持物品是 X 吗」需要 id 与数量；
	 * {@code lore} / {@code custom_data} / {@code enchantments} 给浏览器侧「手中的 描述 / 自定义数据 / 附魔」
	 * 预置数据，形状与快照物品条目一致。
	 */
	private static JsonObject hand(ItemStack stack) {
		JsonObject hand = new JsonObject();
		if (stack == null || stack.isEmpty()) {
			hand.addProperty("id", "");
			hand.addProperty("custom_name", "");
			hand.addProperty("count", 0);
			hand.addProperty("maxDurability", 0);
			hand.addProperty("durability", 0);
			hand.add("lore", WorldQueries.itemLore(null));
			hand.add("custom_data", WorldQueries.itemCustomData(null));
			hand.add("enchantments", WorldQueries.itemEnchantments(null));
			return hand;
		}
		hand.addProperty("id", Registries.ITEM.getId(stack.getItem()).toString());
		// 命名物品的同 id 多实例（三把名字不同的镐）只能靠名字区分，浏览器侧的
		// 「手中的 自定义名称」直接读这个字段：数据取自本 tick 的本地快照，不经过远程调用
		hand.addProperty("custom_name", stack.getCustomName() == null
				? "" : stack.getCustomName().getString());
		hand.addProperty("count", stack.getCount());
		hand.addProperty("maxDurability", stack.getMaxDamage());
		hand.addProperty("durability", durabilityPercent(stack));
		hand.add("lore", WorldQueries.itemLore(stack));
		hand.add("custom_data", WorldQueries.itemCustomData(stack));
		hand.add("enchantments", WorldQueries.itemEnchantments(stack));
		return hand;
	}

	/** 剩余耐久百分比（0–100，一位小数）；不可损坏物品给 100，空手给 0。 */
	private static double durabilityPercent(ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return 0;
		}
		if (!stack.isDamageable()) {
			return 100;
		}
		int max = stack.getMaxDamage();
		if (max <= 0) {
			return 100;
		}
		int remaining = max - stack.getDamage();
		return Math.round(remaining * 1000d / max) / 10d;
	}

	/** 准星指向：方块给坐标与 id，实体给 uuid 与类型。 */
	private static JsonObject aim(MinecraftClient client) {
		JsonObject aim = new JsonObject();
		HitResult target = client.crosshairTarget;
		if (target instanceof BlockHitResult blockHit && target.getType() == HitResult.Type.BLOCK) {
			BlockPos pos = blockHit.getBlockPos();
			BlockState state = client.world.getBlockState(pos);
			aim.addProperty("x", pos.getX());
			aim.addProperty("y", pos.getY());
			aim.addProperty("z", pos.getZ());
			aim.addProperty("block", Registries.BLOCK.getId(state.getBlock()).toString());
			// 「前方有方块吗」判的是这个位置是不是空气，不是「有没有 block 字段」
			aim.addProperty("has", !state.isAir());
			aim.addProperty("entity", "");
			// 字段只增：实体分支才有 uuid，其余分支也得有这个键，脚本不必先判断
			aim.addProperty("entityUuid", "");
			return aim;
		}
		if (target instanceof EntityHitResult entityHit && target.getType() == HitResult.Type.ENTITY) {
			Entity entity = entityHit.getEntity();
			aim.addProperty("x", round(entity.getX()));
			aim.addProperty("y", round(entity.getY()));
			aim.addProperty("z", round(entity.getZ()));
			aim.addProperty("block", "");
			aim.addProperty("has", false);
			aim.addProperty("entity", Registries.ENTITY_TYPE.getId(entity.getType()).toString());
			aim.addProperty("entityUuid", entity.getUuidAsString());
			return aim;
		}
		aim.addProperty("x", 0);
		aim.addProperty("y", 0);
		aim.addProperty("z", 0);
		aim.addProperty("block", "");
		aim.addProperty("has", false);
		aim.addProperty("entity", "");
		aim.addProperty("entityUuid", "");
		return aim;
	}

	/**
	 * 保留三位小数。
	 *
	 * <p>Scratch 的坐标积木本来就按像素/整数用，多出来的精度只会让每包变大；
	 * 三位小数已足够区分 1/1000 格，远小于一个方块。</p>
	 */
	private static double round(double value) {
		return Math.round(value * 1000d) / 1000d;
	}
}

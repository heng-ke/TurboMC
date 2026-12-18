package xyz.turbomc.client.script.action;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.ScreenHandlerProvider;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.script.runtime.FoldedLog;
import xyz.turbomc.client.script.runtime.ScriptContext;
import xyz.turbomc.client.script.runtime.ScratchCast;

import java.util.Locale;
import xyz.turbomc.TurboLog;

/** 容器交互：必须走 clickSlot（与手动点击同一数据包，服务端校验）；点击异步生效，脚本应至少等 1 tick 再读。 */
public final class ContainerActions {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/script");
	/** 服务端的交互距离上限约 4.5 格，超出会被拒绝且不会有任何提示。 */
	private static final double REACH_LIMIT = 5.0d;

	private ContainerActions() {
	}

	public static void registerAll() {
		NativeRegistry.action("action.open_container_at", ContainerActions::openAt);
		NativeRegistry.action("action.click_slot", ContainerActions::clickSlot);
		NativeRegistry.action("action.quick_move_slot", ContainerActions::quickMove);
		NativeRegistry.action("action.close_container", ContainerActions::close);
		NativeRegistry.function("world.container_slots", ContainerActions::containerSlots);
		NativeRegistry.function("world.slot_field", ContainerActions::slotField);
		NativeRegistry.function("world.inventory_query", ContainerActions::inventoryQuery);
		NativeRegistry.function("world.named_slot", ContainerActions::namedSlot);
		NativeRegistry.function("world.named_count", ContainerActions::namedCount);
	}

	/**
	 * 打开指定坐标的容器。
	 *
	 * <p>已经有界面打开时直接返回——在界面里再发右键会点到被 GUI 遮住的画面上，
	 * 很容易误操作到别的东西。</p>
	 */
	private static void openAt(ScriptContext ctx, Object[] args) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null || client.interactionManager == null
				|| client.player == null || client.world == null) {
			return;
		}
		if (client.currentScreen != null) {
			return;
		}
		BlockPos pos = new BlockPos(
				GameActions.clampCoord(ScratchCast.toNumber(args[0])),
				GameActions.clampCoord(ScratchCast.toNumber(args[1])),
				GameActions.clampCoord(ScratchCast.toNumber(args[2])));
		if (!(client.world.getBlockEntity(pos) instanceof Inventory)) {
			return;
		}

		Vec3d center = Vec3d.ofCenter(pos);
		double distance = client.player.getEyePos().distanceTo(center);
		if (distance > REACH_LIMIT) {
			// 服务端会静默拒绝，这里提前说清楚，否则用户只看到「界面没打开」
			FoldedLog.warn(LOG, "container.reach", 5_000L,
					TurboLog.TAG + "[script] 容器距离 {} 格超过交互上限，无法打开", String.format("%.1f", distance));
			return;
		}

		// 刻意不转视角。服务端 onPlayerInteractBlock 只校验 canInteractWithBlockAt 的距离，
		// 不看玩家朝向，命中点由下面的 BlockHitResult 带过去；写 yaw/pitch 反而会把
		// 「走向」的节奏打乱——PathFollower 每 tick 比较角度差，超过 standTurnDeg（默认 30°）
		// 就松前进键站定；ViewSmoother 又会把这次写入当成外部改动，让位一帧再平滑转回来，
		// 表现为「走过去开箱子，人会顿一下再回弹」。想看向容器就自己加「看向坐标」。
		client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND,
				new BlockHitResult(center, Direction.UP, pos, false));
		client.player.swingHand(Hand.MAIN_HAND);
	}

	/** 点击槽位：left 整叠、right 分半、middle 用 CLONE+button2（仅创造模式有效，生存下空操作）；需界面已打开。 */
	private static void clickSlot(ScriptContext ctx, Object[] args) {
		// 菜单值是 left / right / middle，不是数字
		String raw = args.length > 1 ? ScratchCast.toString(args[1]).trim() : "";
		if ("middle".equalsIgnoreCase(raw)) {
			perform(ctx, args, SlotActionType.CLONE, 2);
			return;
		}
		if (!raw.isEmpty() && !"left".equalsIgnoreCase(raw) && !"right".equalsIgnoreCase(raw)) {
			// 拼错的按钮名过去会被静默当成左键（拿起整叠），后果是把容器搞乱，必须说清楚
			warnUnknownButton(raw);
		}
		perform(ctx, args, SlotActionType.PICKUP, "right".equalsIgnoreCase(raw) ? 1 : 0);
	}

	/** 未知按钮名只提示一次，避免循环脚本把日志刷爆。 */
	private static void warnUnknownButton(String raw) {
		FoldedLog.once(LOG, "container.button:" + raw.toLowerCase(Locale.ROOT),
				TurboLog.TAG + "[script] 「点击槽位」的按钮 \"{}\" 无法识别，按 left 处理；可选 left / right / middle", raw);
	}

	/**
	 * 快速移动槽位（相当于 Shift+点击）：容器与背包之间自动转移。
	 *
	 * <p>不需要知道目标格在哪里——服务端按该容器的规则分配，这是搬东西最省的一种方式。</p>
	 */
	private static void quickMove(ScriptContext ctx, Object[] args) {
		perform(ctx, args, SlotActionType.QUICK_MOVE, 0);
	}

	private static void perform(ScriptContext ctx, Object[] args, SlotActionType type, int button) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null || client.interactionManager == null || client.player == null) {
			return;
		}
		ScreenHandler handler = handler(client);
		if (handler == null) {
			return;
		}
		int index = (int) Math.round(ScratchCast.toNumber(args[0]));
		if (index < 0 || index >= handler.slots.size()) {
			return;
		}
		client.interactionManager.clickSlot(handler.syncId, index, Math.max(0, button), type, client.player);
	}

	/** 关闭当前界面；没有界面时什么也不做。 */
	private static void close(ScriptContext ctx, Object[] args) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null || client.player == null) {
			return;
		}
		if (client.currentScreen != null) {
			client.player.closeHandledScreen();
		}
	}

	/** 当前界面的槽位总数；没有界面时为 0——脚本据此判断「到底打开了没有」。 */
	private static Object containerSlots(ScriptContext ctx, Object[] args) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null) {
			return 0d;
		}
		ScreenHandler handler = handler(client);
		return handler == null ? 0d : (double) handler.slots.size();
	}

	/** 「槽位 [INDEX] 的 [字段]」合并块：只做字段分派，未开界面/越界时文本为空、数值为 0。 */
	private static Object slotField(ScriptContext ctx, Object[] args) {
		String field = args.length > 1
				? ScratchCast.toString(args[1]).trim().toLowerCase(Locale.ROOT) : "id";
		ItemStack stack = stackAt(ctx, args);
		boolean empty = stack == null || stack.isEmpty();
		switch (field) {
			case "amount" -> {
				return empty ? 0d : (double) stack.getCount();
			}
			case "max_durability" -> {
				return empty ? 0d : (double) stack.getMaxDamage();
			}
			case "damage" -> {
				return empty ? 0d : (double) stack.getDamage();
			}
			case "custom_name" -> {
				if (empty || stack.getCustomName() == null) {
					return "";
				}
				return stack.getCustomName().getString();
			}
			// lore / custom_data / enchantments：与快照字段同形（JSON 文本），空槽给 "[]" / "{}"
			case "lore" -> {
				return JsonText.stringify(WorldQueries.itemLore(stack));
			}
			case "custom_data" -> {
				return JsonText.stringify(WorldQueries.itemCustomData(stack));
			}
			case "enchantments" -> {
				return JsonText.stringify(WorldQueries.itemEnchantments(stack));
			}
			default -> {
				return empty ? "" : Registries.ITEM.getId(stack.getItem()).toString();
			}
		}
	}

	/** 「[范围] 中 [ITEM] 的 [数量 / 首个槽位]」：背包与界面两套槽位由 RANGE 显式选择；any 只计非空槽、空串仍查不到；找不到返回 0 / -1。 */
	private static Object inventoryQuery(ScriptContext ctx, Object[] args) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null || client.player == null) {
			return 0d;
		}
		boolean screen = args.length > 0 && "screen".equalsIgnoreCase(ScratchCast.toString(args[0]).trim());
		boolean firstSlot = args.length > 2 && "first_slot".equalsIgnoreCase(ScratchCast.toString(args[2]).trim());
		// 'any'（菜单首项）= 任意非空物品：数量按件累加、首个槽位给第一个非空槽，量纲与
		// 选具体物品时一致。空串**不算**任意——它一直是「查不到」，不能因为多了这个选项
		// 就让留空的行为从 0 变成总数。
		String raw = ScratchCast.toString(args.length > 1 ? args[1] : "").trim();
		boolean anyItem = "any".equalsIgnoreCase(raw);
		Item wanted = anyItem ? null : ItemIds.resolve(raw);
		if (!anyItem && wanted == null) {
			return firstSlot ? -1d : 0d;
		}
		if (screen) {
			ScreenHandler handler = handler(client);
			if (handler == null) {
				return firstSlot ? -1d : 0d;
			}
			int total = 0;
			for (int index = 0; index < handler.slots.size(); index++) {
				ItemStack stack = handler.getSlot(index).getStack();
				if (stack == null || stack.isEmpty() || (!anyItem && stack.getItem() != wanted)) {
					continue;
				}
				if (firstSlot) {
					return (double) index;
				}
				total += stack.getCount();
			}
			return firstSlot ? -1d : (double) total;
		}
		PlayerInventory inventory = client.player.getInventory();
		int total = 0;
		for (int i = 0; i < inventory.size(); i++) {
			ItemStack stack = inventory.getStack(i);
			if (stack.isEmpty() || (!anyItem && stack.getItem() != wanted)) {
				continue;
			}
			if (firstSlot) {
				return (double) i;
			}
			total += stack.getCount();
		}
		return firstSlot ? -1d : (double) total;
	}

	/** 「[范围] 中名为 [NAME] 的槽位」：按 custom_name 匹配，名称留空查不到；找不到返回 -1。 */
	private static Object namedSlot(ScriptContext ctx, Object[] args) {
		return namedScan(ctx, args, true);
	}

	/**
	 * 「[范围] 中名为 [NAME] 的数量」，与 {@link #namedSlot} 同一套判据与遍历。
	 * 找不到返回 0；同名多叠按格累加（与 {@code inventory_query} 的数量口径一致）。
	 */
	private static Object namedCount(ScriptContext ctx, Object[] args) {
		return namedScan(ctx, args, false);
	}

	private static Object namedScan(ScriptContext ctx, Object[] args, boolean firstSlot) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		String wanted = args.length > 1 ? ScratchCast.toString(args[1]).trim() : "";
		if (client == null || client.player == null || wanted.isEmpty()) {
			return firstSlot ? -1d : 0d;
		}
		boolean screen = args.length > 0 && "screen".equalsIgnoreCase(ScratchCast.toString(args[0]).trim());
		if (screen) {
			ScreenHandler handler = handler(client);
			if (handler == null) {
				return firstSlot ? -1d : 0d;
			}
			int total = 0;
			for (int index = 0; index < handler.slots.size(); index++) {
				ItemStack stack = handler.getSlot(index).getStack();
				if (!ItemNames.matches(ItemNames.of(stack), wanted)) {
					continue;
				}
				if (firstSlot) {
					return (double) index;
				}
				total += stack.getCount();
			}
			return firstSlot ? -1d : (double) total;
		}
		PlayerInventory inventory = client.player.getInventory();
		int total = 0;
		for (int i = 0; i < inventory.size(); i++) {
			ItemStack stack = inventory.getStack(i);
			if (!ItemNames.matches(ItemNames.of(stack), wanted)) {
				continue;
			}
			if (firstSlot) {
				return (double) i;
			}
			total += stack.getCount();
		}
		return firstSlot ? -1d : (double) total;
	}

	/**
	 * 取指定槽位的物品栈；界面未打开或索引越界时返回 {@code null}。
	 *
	 * <p>刻意用 {@code null} 而不是 {@code ItemStack.EMPTY}：后者是静态常量，
	 * 类加载时会触发 Minecraft 的 Bootstrap，在纯 JVM 冒烟测试里会直接崩。</p>
	 */
	private static ItemStack stackAt(ScriptContext ctx, Object[] args) {
		MinecraftClient client = (MinecraftClient) ctx.handle();
		if (client == null) {
			return null;
		}
		ScreenHandler handler = handler(client);
		if (handler == null) {
			return null;
		}
		int index = (int) Math.round(ScratchCast.toNumber(args.length > 0 ? args[0] : 0));
		if (index < 0 || index >= handler.slots.size()) {
			return null;
		}
		return handler.getSlot(index).getStack();
	}

	private static ScreenHandler handler(MinecraftClient client) {
		if (client.currentScreen instanceof ScreenHandlerProvider<?> provider) {
			return provider.getScreenHandler();
		}
		return null;
	}
}

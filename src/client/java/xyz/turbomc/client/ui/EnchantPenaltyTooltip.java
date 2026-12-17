package xyz.turbomc.client.ui;

import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.List;

/** F3+H 高级浮窗追加铁砧「先前工作惩罚」及下次加工后的值（≥ 40 服务端拒绝执行）；仅 isAdvanced() 时显示，无需独立开关。 */
public final class EnchantPenaltyTooltip {
	private static final int ANVIL_LEVEL_LIMIT = 40;

	private EnchantPenaltyTooltip() {
	}

	public static void register() {
		ItemTooltipCallback.EVENT.register(EnchantPenaltyTooltip::append);
	}

	/** 一次铁砧加工后的惩罚：结果取双方最大值，再 ×2+1。 */
	public static int nextCost(int current) {
		return current * 2 + 1;
	}

	private static void append(ItemStack stack, Item.TooltipContext context,
							   TooltipType type, List<Text> lines) {
		if (!type.isAdvanced()) {
			return;
		}
		// 组件缺省即惩罚 0（未加工过的物品）。老大要求零值也显示，便于确认功能在工作。
		Integer stored = stack.get(DataComponentTypes.REPAIR_COST);
		int cost = stored == null ? 0 : stored;
		int next = nextCost(cost);
		Text line = cost == 0
				? Text.translatable("tooltip.turbomc.repair_cost.none", next)
				: Text.translatable("tooltip.turbomc.repair_cost", cost, next);
		lines.add(line.copy()
				.formatted(next >= ANVIL_LEVEL_LIMIT ? Formatting.RED : Formatting.GRAY));
	}
}

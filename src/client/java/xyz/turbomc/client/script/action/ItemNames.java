package xyz.turbomc.client.script.action;

import net.minecraft.item.ItemStack;

/**
 * 物品自定义名称（铁砧重命名、命名牌、命令带 {@code custom_name}）的读取与比较。
 *
 * <p>单独成类是因为「按名字查槽位」「按名字查数量」「手中的自定义名称」三处要用同一套判据：
 * 读法必须都走 {@code getCustomName().getString()}（去样式码），比较必须都去首尾空白。
 * 任何一处各写各的，就会出现「一个积木查得到、另一个查不到」的隐蔽不一致。</p>
 */
public final class ItemNames {

	private ItemNames() {
	}

	/** 物品的自定义名称；未命名或空栈返回空串（不是 {@code null}，调用方不必再判空）。 */
	public static String of(ItemStack stack) {
		if (stack == null || stack.isEmpty() || stack.getCustomName() == null) {
			return "";
		}
		return stack.getCustomName().getString();
	}

	/**
	 * 名称条件是否成立。
	 *
	 * <p>条件为空一律成立——这表示「不按名字过滤」，是 {@code entity_count} 保留旧行为的
	 * 依据（老工程里没有这个参数）。非空时按去首尾空白的原文精确比较，大小写敏感：
	 * 名称是玩家自己输入的，不该被脚本改写大小写。</p>
	 */
	public static boolean matches(String actual, String wanted) {
		if (wanted == null || wanted.isEmpty()) {
			return true;
		}
		return actual != null && actual.trim().equals(wanted);
	}
}

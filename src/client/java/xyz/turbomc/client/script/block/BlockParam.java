package xyz.turbomc.client.script.block;

import java.util.List;

/** 积木参数规格：name 须与 sb3 字段/输入名一致；field 决定值来自 fields 还是 inputs；acceptsReporter=false 时表达式会被记为丢弃。 */
public record BlockParam(String name, boolean field, ParamKind kind, String defaultValue,
						 List<String> options, boolean acceptsReporter) {

	public static BlockParam text(String name, String defaultValue) {
		return new BlockParam(name, false, ParamKind.TEXT, defaultValue, List.of(), false);
	}

	public static BlockParam fieldText(String name, String defaultValue) {
		return new BlockParam(name, true, ParamKind.TEXT, defaultValue, List.of(), false);
	}

	/**
	 * 文本字段，但允许被表达式替换（等价于 Scratch 里 {@code acceptReporters: true} 的菜单/文本）。
	 *
	 * <p>导入时字面量落 {@code fields}，接了表达式则落 {@code inputs}；
	 * 渲染时会同时查看这两处，两种写法都能读出值。</p>
	 */
	public static BlockParam fieldOrExpr(String name, String defaultValue) {
		return new BlockParam(name, true, ParamKind.TEXT, defaultValue, List.of(), true);
	}

	public static BlockParam number(String name, String defaultValue) {
		return new BlockParam(name, false, ParamKind.NUMBER, defaultValue, List.of(), false);
	}

	public static BlockParam bool(String name, String defaultValue) {
		return new BlockParam(name, false, ParamKind.BOOLEAN, defaultValue, List.of(), false);
	}

	public static BlockParam fieldOption(String name, String defaultValue, String... options) {
		return new BlockParam(name, true, ParamKind.ENUM, defaultValue, List.of(options), false);
	}
}

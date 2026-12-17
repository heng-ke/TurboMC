package xyz.turbomc.client.script.vm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import xyz.turbomc.client.script.sb3.Sb3Importer;

/** 深度保护冒烟：上万积木的 next 链必须被截断为可读提示而非 StackOverflowError；直接调 Sb3Importer.parse 验证深度限制本身。 */
public final class DepthSmokeTest {
	/** 远超默认线程栈能承受的递归深度。 */
	private static final int CHAIN = 20_000;
	/** 已映射、无输入的积木，链里用它只是为了构造长 next 链。 */
	private static final String OPCODE = "event_whenflagclicked";
	private static final String TRUNCATED = "积木嵌套超过";

	public static void main(String[] args) {
		Sb3Importer.Result result;
		try {
			result = Sb3Importer.parse(project(CHAIN));
		} catch (StackOverflowError e) {
			System.out.println("DEPTH SMOKE FAIL：栈溢出未被拦截");
			System.exit(1);
			return;
		} catch (RuntimeException e) {
			System.out.println("DEPTH SMOKE FAIL：解析抛异常 " + e);
			System.exit(1);
			return;
		}

		boolean truncated = result.unsupported().stream().anyMatch(text -> text.startsWith(TRUNCATED));
		System.out.println("[depth] 积木 " + CHAIN + "，脚本 " + result.scripts().size()
				+ "，截断提示 " + truncated + "，不支持项 " + result.unsupported().size());
		boolean ok = truncated && result.scripts().size() == 1;
		System.out.println(ok ? "DEPTH SMOKE PASS" : "DEPTH SMOKE FAIL");
		System.exit(ok ? 0 : 1);
	}

	/** 造一个只有一条超长链的 project.json 结构。 */
	private static JsonObject project(int chain) {
		JsonObject blocks = new JsonObject();
		for (int i = 0; i < chain; i++) {
			JsonObject block = new JsonObject();
			block.addProperty("opcode", OPCODE);
			// 末块没有 next；addProperty(String, null) 写的是 JsonNull，nextId 会判成"没有"
			block.addProperty("next", i + 1 < chain ? "b" + (i + 1) : null);
			block.addProperty("topLevel", i == 0);
			blocks.add("b" + i, block);
		}
		JsonObject target = new JsonObject();
		target.addProperty("isStage", true);
		target.addProperty("name", "Stage");
		target.add("blocks", blocks);

		JsonArray targets = new JsonArray();
		targets.add(target);
		JsonObject root = new JsonObject();
		root.add("targets", targets);
		return root;
	}
}

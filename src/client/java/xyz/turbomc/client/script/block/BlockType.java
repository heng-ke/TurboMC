package xyz.turbomc.client.script.block;

import java.util.List;

/** 积木类型元数据：id 唯一标识、shape 决定视觉归类、template 为显示模板（空串回退「积木名 参数=值」）。 */
public record BlockType(String id, String category, BlockShape shape, List<BlockParam> params,
						String template) {

	public BlockType(String id, String category, BlockShape shape, List<BlockParam> params) {
		this(id, category, shape, params, "");
	}

	public BlockType(String id, String category, BlockShape shape) {
		this(id, category, shape, List.of(), "");
	}

	public boolean hasTemplate() {
		return template != null && !template.isEmpty();
	}
}

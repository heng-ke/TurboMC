/*
 * turbomc 的 VM 引导脚本（Rhino 侧），在 scratch-globals.js 与扩展之后执行。
 *
 * 职责：
 *  1. 把扩展里所有积木方法替换成「转发到 Java 动作层」的实现，
 *     扩展文件本身保持原样（浏览器里仍然可用）；
 *  2. 暴露 __tmc* 入口给 Java 侧调用。
 *
 * 参数顺序取自积木显示文本里的 [NAME] 占位符——这是唯一与 arguments 一一对应
 * 且顺序可靠的来源（对象 key 顺序在 ES5 里不保证）。
 */

if (!Scratch || !Scratch.__instance) {
	throw new Error('TurboMC 扩展未注册：检查 scratch-globals.js 与扩展的加载顺序');
}

var __tmcInfo = Scratch.__instance.getInfo();

/**
 * 把桥的返回值归一化成 JS 原始布尔。
 *
 * <p>桥的方法签名返回 {@code Object}，Rhino 的 {@code WrapFactory} 已把
 * {@code Boolean} 直接转成 JS 原始布尔，所以第一分支就是常态。</p>
 *
 * <p>保留字符串兜底是为了防御：万一某个值仍以包装对象形式到达
 * （例如将来改回默认 {@code WrapFactory}），{@code Boolean(value)} 对包装对象
 * 同样返回 true，只能按字符串比对。</p>
 */
function __tmcAsBoolean(value) {
	if (value === true || value === false) {
		return value;
	}
	return String(value) === 'true';
}

/**
 * 布尔归一化自检（冒烟测试用）。
 *
 * <p>先断言<b>归一化真的装到了积木上</b>（{@code __tmcBooleanBlocks} 是安装期统计的
 * 「被识别为布尔」的积木数）。少了这一条，判定常量写错时本函数依旧全绿——
 * 那是上一版的真实事故：辅助函数没问题，接线断了，所有「是/否」积木恒真。</p>
 *
 * <p>其余两项覆盖常态与兜底：原生布尔直接返回；再人为造一个
 * {@code java.lang.Boolean} 包装对象，模拟 {@code WrapFactory} 未生效时的形态。</p>
 */
function __tmcBooleanSelfTest() {
	var wrappedFalse = new Packages.java.lang.Boolean(false);
	return __tmcBooleanBlocks > 0
		&& __tmcAsBoolean(true) === true
		&& __tmcAsBoolean(false) === false
		&& __tmcAsBoolean(null) === false
		&& __tmcAsBoolean(undefined) === false
		&& __tmcAsBoolean(wrappedFalse) === false;
}

var __tmcOrder = {};
for (var __i = 0; __i < __tmcInfo.blocks.length; __i++) {
	var __b = __tmcInfo.blocks[__i];
	// 实参顺序只认构建期生成的 argOrder（按中文文案算），与界面语言无关。
	// 无参数的块没有这个字段，下面的包装器用 `|| []` 兜住。
	__tmcOrder[__b.opcode] = __b.argOrder;
}

/**
 * 「查询落变量」系列：积木 opcode → 取值用的桥 opcode。
 *
 * <p>这类积木由 JS 层先取值再写 VM 变量（宿主碰不到浏览器/VM 的变量表）；
 * 值本身仍走桥，参数名与源积木一致，只是最后一个 VAR 不下发。</p>
 */
var __tmcIntoVarSources = {
	queryBlockVar: 'turbomc_blockAt',
	queryBlockJsonVar: 'turbomc_blockJson',
	queryScanVar: 'turbomc_scanJson',
	queryNearestVar: 'turbomc_nearestBlockField'
};

var __tmcBridge = null;
function __tmcApi() {
	if (__tmcBridge === null) {
		__tmcBridge = Packages.xyz.turbomc.client.script.vm.ScriptBridge;
	}
	return __tmcBridge;
}

/* ---- 阻塞动作：按帧兑现的 Promise ---- */

var __tmcTick = 0;
var __tmcPending = [];

/**
 * 让当前脚本挂起 ticks 帧，返回 Promise。
 * scratch-vm 见到 thenable 会把线程置为 PROMISE_WAIT，兑现后才继续下一块。
 */
function __tmcWaitTicks(ticks) {
	var frames = Math.max(1, Math.floor(ticks));
	return new Promise(function (resolve) {
		__tmcPending.push({resolve: resolve, until: __tmcTick + frames});
	});
}

/** 每帧推进：兑现到期的等待，并清空微任务队列。 */
function __tmcPumpPromises() {
	__tmcTick++;
	if (__tmcPending.length > 0) {
		var remain = [];
		for (var i = 0; i < __tmcPending.length; i++) {
			var item = __tmcPending[i];
			var finished = __tmcTick >= item.until;
			// 条件型等待：每帧问一次宿主，满足即提前结束
			if (!finished && item.check) {
				finished = __tmcApi().poll(item.check) === true;
			}
			if (finished) {
				item.resolve();
			} else {
				remain.push(item);
			}
		}
		__tmcPending = remain;
	}
	if (typeof __flushMicro === 'function') {
		__flushMicro();
	}
	return __tmcPending.length;
}

/**
 * 条件型等待：每帧回调 {@code ScriptBridge.poll(checkKey)}，返回 true 或超时才继续。
 * 用于「等待方块被挖破」这类没有固定时长的动作。
 */
function __tmcWaitUntil(checkKey, maxTicks) {
	var limit = Math.max(1, Math.floor(maxTicks || 200));
	return new Promise(function (resolve) {
		__tmcPending.push({resolve: resolve, until: __tmcTick + limit, check: checkKey});
	});
}

/*
 * 覆盖方法体。
 * - 帽子积木补一个恒真实现：startHats 会调用其方法判断条件，
 *   缺失时会因读到 undefined 而崩（扩展原本假定浏览器里由 UI 触发）；
 * - 其余积木统一转发，参数按 __tmcOrder 的顺序取出；
 * - 布尔积木的返回值必须归一化成 JS 原始布尔，见下方注释；
 * - 若动作声明了等待帧数，则返回 Promise 挂起线程。
 */

/**
 * 已识别为布尔的积木数，供 {@code __tmcBooleanSelfTest} 断言「归一化真的装上了」。
 *
 * <p>这个计数存在的理由：上一版用 {@code block.blockType === 'Boolean'} 判定，
 * 而本仓库的 {@code scratch-globals.js} 垫片给的是 {@code 'boolean'}（上游 scratch-vm
 * 才是大写的 {@code 'Boolean'}）。结果每个布尔积木都走了「不归一化」分支，
 * 归一化形同虚设，自检却只测辅助函数、照样通过——假绿。</p>
 */
var __tmcBooleanBlocks = 0;

/*
 * JSON 一族不走桥：json-core.es5.js 是与浏览器同一份实现，本机直接求值。
 *
 * <p>为什么不保留「桥 → Java」这条路：两份实现一旦分叉，就会出现「开发时对、发布后错」。
 * 统一到 JS 之后，Rhino 的解释开销比 Java 慢，但换来的是单份实现与单份用例；
 * 实测开销集中在逐元素操作，属于可接受的取舍。</p>
 */
var __tmcJson = typeof createJsonLite === 'function' ? createJsonLite() : null;
if (!__tmcJson) {
	print('[turbomc] JSON 核心未加载（json-core.es5.js），JSON 积木将返回空值');
}

/** 把按名字传的 args 依 argOrder 拍平成有序数组，与桥的入参形态保持一致。 */
function __tmcArgsInOrder(names, args) {
	var out = [];
	for (var i = 0; i < names.length; i++) {
		out.push(args ? args[names[i]] : undefined);
	}
	return out;
}

/** 装一块纯计算积木：调用时只做「取参 + 本地计算」，热路径上不经过桥。 */
function __tmcJsonBlock(fn, names) {
	return function (args) {
		return fn(__tmcArgsInOrder(names, args));
	};
}

/**
 * 「把列表设为数组」的取值转换：列表项只能是标量。
 *
 * <p>对象/数组转 JSON 文本、{@code null} 变空串——与浏览器侧 writeVmList 一致。
 * 不这么转，塞进去的对象只会变成 {@code [object Object]}，一进一出结构就没了。</p>
 */
function __tmcJsonListValues(json) {
	var value;
	try {
		value = JSON.parse(json);
	} catch (e) {
		return null;
	}
	if (!Array.isArray(value)) {
		return null;
	}
	var out = [];
	for (var i = 0; i < value.length; i++) {
		var item = value[i];
		if (item === null || item === undefined) {
			out.push('');
		} else if (typeof item === 'object') {
			out.push(JSON.stringify(item));
		} else {
			out.push(item);
		}
	}
	return out;
}

/** 取名字参数：只有 undefined 算缺省，null 与原来一样转成 "null"。 */
function __tmcNameArg(value) {
	return value === undefined ? '' : String(value);
}

for (var __j = 0; __j < __tmcInfo.blocks.length; __j++) {
	(function (block) {
		// 没有 opcode 的条目不是积木：LABEL（面板分类标题）与 BUTTON 都属于这类。
		// 这类条目若被当成积木包一层，会往 Scratch.__instance 上写一个名为 "undefined" 的方法，
		// 真正的问题（后续有积木忘了写 opcode）反而被掩盖。
		if (!block.opcode) {
			return;
		}
		// 形状判断一律大小写无关：垫片与上游常量不一致，这里不能依赖其中一个具体写法
		var shape = String(block.blockType || '').toLowerCase();
		if (shape === 'hat') {
			Scratch.__instance[block.opcode] = function () {
				return true;
			};
			return;
		}
		var names = __tmcOrder[block.opcode] || [];
		// 布尔积木必须归一化：桥的返回值若不是 JS 原始布尔，scratch 的 Cast.toBoolean
		// 会把 false 也判真（历史 bug：所有「是/否」积木恒真）
		var isBoolean = shape === 'boolean';
		if (isBoolean) {
			__tmcBooleanBlocks++;
		}
		// 纯计算的 JSON 积木：安装期就换成直接调用，运行期不做 opcode 判断。
		var local = __tmcJson ? __tmcJson.blocks[block.opcode] : null;
		if (local) {
			Scratch.__instance[block.opcode] = __tmcJsonBlock(local, names);
			return;
		}
		// 两块读写 VM 列表的积木需要 VM 内部状态，仍在本机实现，只是要等 __tmcVm 就绪。
		if (block.opcode === 'jsonVmGetList') {
			Scratch.__instance[block.opcode] = function (args) {
				var json = __tmcReadList(__tmcNameArg(args ? args.list : undefined));
				// 列表不存在给空串；存在但为空给 "[]"——两者语义不同，不能合并
				return json === null ? '' : json;
			};
			return;
		}
		if (block.opcode === 'jsonVmSetList') {
			Scratch.__instance[block.opcode] = function (args) {
				var values = __tmcJsonListValues(__tmcNameArg(args ? args.json : undefined));
				if (values !== null) {
					__tmcSetList(__tmcNameArg(args ? args.list : undefined), JSON.stringify(values));
				}
				// 命令积木返回 undefined：VM 不会把它当 Promise 去等
				return undefined;
			};
			return;
		}
		// 「查询落变量」系列：本机同步取值后写 VM 变量，与浏览器侧 __tmcIntoVar 同语义
		// （只写已存在的变量；找不到就什么也不做）。VAR 不是源积木的参数，下发前剔掉。
		var intoVarSource = __tmcIntoVarSources[block.opcode];
		if (intoVarSource) {
			Scratch.__instance[block.opcode] = function (args) {
				var all = __tmcOrder[block.opcode] || [];
				var valueNames = [];
				for (var n = 0; n < all.length; n++) {
					if (all[n] !== 'VAR') {
						valueNames.push(all[n]);
					}
				}
				var value = __tmcApi().call(intoVarSource, valueNames, args);
				__tmcSetVariable(__tmcNameArg(args ? args.VAR : undefined), value);
				return undefined;
			};
			return;
		}
		Scratch.__instance[block.opcode] = function (args, util) {
			// 「聊天 [来源]」优先读「线程自带的副本」，理由见 __tmcThreadChat。
			// 两种来源的差别：trigger 只认副本（没有就返回空串，刻意不回落全局，
			// 否则它就等同于「最近的聊天」，失去存在意义）；last 优先副本、再走桥取全局。
			var tagged = __tmcThreadChat(util);
			if (block.opcode === 'chatSource') {
				if (String((args && args.SOURCE) || 'last') === 'trigger') {
					return tagged === null ? '' : tagged;
				}
				if (tagged !== null) {
					return tagged;
				}
			}
			var result = __tmcApi().call('turbomc_' + block.opcode, names, args);
			// 条件型等待优先：它表达的是「等到某事发生」，不能用固定帧数代替
			var check = __tmcApi().takeWaitCheck();
			if (check) {
				return __tmcWaitUntil(check, __tmcApi().takeWaitLimit());
			}
			var wait = __tmcApi().takeWaitTicks();
			if (wait > 0) {
				return __tmcWaitTicks(wait);
			}
			return isBoolean ? __tmcAsBoolean(result) : result;
		};
	})(__tmcInfo.blocks[__j]);
}

var __tmcVm = null;

/** 取 VM 的输入设备容器；未就绪返回 null。 */
function __tmcDevices(virtualMachine) {
	var runtime = virtualMachine && virtualMachine.runtime;
	return (runtime && runtime.ioDevices) || null;
}

/**
 * 把「按下 [键]?」的数据源接到宿主。
 *
 * scratch-vm 的 Keyboard 只在浏览器里由 keydown / keyup 写入 _keysPressed，
 * 游戏内没有任何 DOM 事件，不接管的话该积木恒为 false 且不报错。
 * {@code ioQuery} 取的是设备实例上的方法（{@code device[query].apply(device, args)}），
 * 因此覆写实例属性即可生效，不必改动 vm.es5.js。
 */
function __tmcInstallKeyboard(virtualMachine) {
	var devices = __tmcDevices(virtualMachine);
	var keyboard = devices && devices.keyboard;
	if (!keyboard) {
		print('[turbomc] 键盘设备缺失，「按下 [键]?」将恒为假');
		return;
	}
	keyboard.getKeyIsDown = function (key) {
		return __tmcAsBoolean(__tmcApi().keyDown(key === undefined || key === null ? '' : String(key)));
	};
	// 标记：供冒烟测试断言钩子确实装到了设备实例上（原型方法本身仍在，容易误判）
	keyboard.__tmcHooked = true;
}

/**
 * 把「鼠标按下?」的数据源接到宿主。
 *
 * <p>同理：Mouse 设备的 {@code _isDown} 只由浏览器 mousedown / mouseup 写入，游戏内恒为
 * false。Scratch 该积木不区分按钮，这里按「任意键按下」判定，与浏览器语义一致；
 * 需要区分左右中键请用扩展积木「按下鼠标 [按钮]?」。</p>
 */
function __tmcInstallMouse(virtualMachine) {
	var devices = __tmcDevices(virtualMachine);
	var mouse = devices && devices.mouse;
	if (!mouse) {
		print('[turbomc] 鼠标设备缺失，「鼠标按下?」将恒为假');
		return;
	}
	mouse.getIsDown = function () {
		return __tmcAsBoolean(__tmcApi().mouseDown('any'));
	};
	mouse.__tmcHooked = true;
}

/** 键盘钩子是否已安装（冒烟测试用，正常运行无调用方）。 */
function __tmcKeyboardHooked() {
	var devices = __tmcDevices(__tmcVm);
	return !!(devices && devices.keyboard && devices.keyboard.__tmcHooked === true);
}

/**
 * 把「用户名」接到宿主。
 *
 * <p>userData 设备存在，但 {@code _username} 默认是空串——浏览器里由 GUI 注入，
 * 游戏内没有这一层，不接管就会得到空字符串（积木看起来"能用"，值永远为空）。</p>
 */
function __tmcInstallUserData(virtualMachine) {
	var devices = __tmcDevices(virtualMachine);
	var userData = devices && devices.userData;
	if (!userData) {
		print('[turbomc] userData 设备缺失，「用户名」将返回空');
		return;
	}
	userData.getUsername = function () {
		return __tmcApi().username();
	};
	userData.__tmcHooked = true;
}

/** 用户名钩子是否已安装（冒烟测试用）。 */
function __tmcUserHooked() {
	var devices = __tmcDevices(__tmcVm);
	return !!(devices && devices.userData && devices.userData.__tmcHooked === true);
}

/* ---- 询问并等待 ---- */

var __tmcAskInstalled = false;

/**
 * 把「询问 [问题] 并等待」接到宿主。
 *
 * <p>VM 提问时会 {@code emit('QUESTION', 问题)}，宿主弹窗后用 {@code emit('ANSWER', 文本)}
 * 回填；「回答」积木由 VM 自己维护。</p>
 *
 * <p>两种取值要分清楚：<b>null 表示「没有待提问」</b>（停止工程、队列清空时发出），
 * 收到就忽略；<b>空串表示角色可见</b>——此时问题已经通过 {@code SAY} 事件显示在气泡上，
 * 但仍需要输入框，所以照常弹窗。把两者混为一谈会导致「角色可见时提问永远等不到回答」。</p>
 */
function __tmcInstallAsk(virtualMachine) {
	var runtime = virtualMachine && virtualMachine.runtime;
	if (!runtime || typeof runtime.on !== 'function') {
		print('[turbomc] runtime 不支持事件监听，「询问并等待」不可用');
		return;
	}
	runtime.on('QUESTION', function (question) {
		if (question === null || question === undefined) {
			return;
		}
		__tmcApi().askQuestion(String(question));
	});
	__tmcAskInstalled = true;
}

function __tmcAskHooked() {
	return __tmcAskInstalled === true;
}

/**
 * 把界面提交的回答交给 VM。
 *
 * <p>必须在这里 emit（而不是界面回调里）：emit 会推动线程状态，放在 step 开头执行，
 * 保证它总在 VM 的运行边界上。</p>
 */
function __tmcFlushAnswer() {
	var answer = __tmcApi().takeAnswer();
	if (answer !== null && answer !== undefined) {
		__tmcVm.runtime.emit('ANSWER', String(answer));
	}
}

/* ---- HUD 监视器（显示 / 隐藏 变量与列表） ---- */

var __tmcMonitorInstalled = false;

/**
 * 从积木参数里取名字。
 *
 * <p>「显示变量 / 显示列表」的参数不是字符串，而是 VM 内部的变量 / 列表对象
 * （原生实现直接用 {@code args.VARIABLE.id}）。所以这里按对象取 {@code name}，
 * 只在退化情况下才当字符串处理。</p>
 */
function __tmcParamName(raw) {
	if (raw === undefined || raw === null) {
		return '';
	}
	if (typeof raw === 'object') {
		if (raw.name !== undefined && raw.name !== null) {
			return String(raw.name);
		}
		if (raw.id !== undefined && raw.id !== null) {
			return String(raw.id);
		}
		return '';
	}
	return String(raw);
}

/**
 * 接管 4 个「显示 / 隐藏」积木。
 *
 * <p>它们是原生 opcode，执行时不会通知宿主，而游戏内没有舞台监视器。只能覆写原生积木表
 * {@code runtime._primitives}——这是压缩后的私有名，升级 vm.es5.js 时可能改名，
 * 因此缺失时明确打印，不静默失效。</p>
 */
function __tmcInstallMonitors(virtualMachine) {
	var runtime = virtualMachine && virtualMachine.runtime;
	var primitives = runtime && runtime._primitives;
	if (!primitives) {
		print('[turbomc] 原生积木表缺失，「显示 / 隐藏 变量」不会有反应');
		return;
	}
	var hook = function (kind, fieldName, visible) {
		return function (args) {
			var name = __tmcParamName(args ? args[fieldName] : null);
			if (name !== '') {
				__tmcApi().monitor(kind, name, visible);
			}
		};
	};
	primitives['data_showvariable'] = hook('var', 'VARIABLE', true);
	primitives['data_hidevariable'] = hook('var', 'VARIABLE', false);
	primitives['data_showlist'] = hook('list', 'LIST', true);
	primitives['data_hidelist'] = hook('list', 'LIST', false);
	__tmcMonitorInstalled = true;
}

function __tmcMonitorHooked() {
	return __tmcMonitorInstalled === true;
}

/** 读取列表内容（JSON 数组字符串），供 HUD 监视器显示。 */
/**
 * 读取列表内容（JSON 数组），供 HUD 监视器显示。
 *
 * <p><b>为什么要看两个地方</b>：这套 scratch-vm 把变量与列表<b>统一存在
 * {@code target.variables} 里</b>，用 {@code type} 区分（{@code "list"} / 空串）。
 * 只遍历 {@code target.lists} 会永远拿到空——那是旧数据模型的位置，
 * 表现为「HUD 上的列表一直是空的」，而列表里其实早有数据。</p>
 */
/**
 * 按名字找列表变量。
 *
 * <p>现代数据模型把列表放在 {@code target.variables} 里、用 {@code type === 'list'} 区分；
 * 旧模型单独挂在 {@code target.lists} 上。两处都看（ARCHITECTURE §17）。</p>
 */
function __tmcFindList(name) {
	if (!__tmcVm) {
		return null;
	}
	var targets = __tmcVm.runtime.targets;
	for (var t = 0; t < targets.length; t++) {
		var target = targets[t];
		var vars = target.variables || {};
		for (var id in vars) {
			var item = vars[id];
			if (item && item.name === name && item.type === 'list') {
				return item;
			}
		}
		var lists = target.lists || {};
		for (var listId in lists) {
			var legacy = lists[listId];
			if (legacy && legacy.name === name) {
				return legacy;
			}
		}
	}
	return null;
}

/** 按名字找普通变量（{@code type} 不是 {@code list}），与 __tmcFindList 同一套遍历顺序。 */
function __tmcFindVariable(name) {
	if (!__tmcVm) {
		return null;
	}
	var targets = __tmcVm.runtime.targets;
	for (var t = 0; t < targets.length; t++) {
		var vars = targets[t].variables || {};
		for (var id in vars) {
			var item = vars[id];
			if (item && item.name === name && item.type !== 'list') {
				return item;
			}
		}
	}
	return null;
}

/** 写同名变量；找不到直接放弃（不创建），与「把列表设为数组」一致。 */
function __tmcSetVariable(name, value) {
	var found = __tmcFindVariable(name);
	if (!found) {
		return false;
	}
	found.value = value;
	return true;
}

function __tmcGetList(name) {
	var found = __tmcFindList(name);
	return found ? JSON.stringify(found.value || []) : '[]';
}

/** JSON 积木用：列表不存在返回 null，调用方据此给空串（区别于「存在但为空」）。 */
function __tmcReadList(name) {
	var found = __tmcFindList(name);
	return found ? JSON.stringify(found.value || []) : null;
}

/** 用 JSON 数组覆盖列表内容；返回是否成功。 */
function __tmcSetList(name, json) {
	var found = __tmcFindList(name);
	if (!found) {
		return false;
	}
	var value;
	try {
		value = JSON.parse(json);
	} catch (e) {
		return false;
	}
	if (!Array.isArray(value)) {
		return false;
	}
	found.value = value;
	return true;
}

/** 鼠标钩子是否已安装（冒烟测试用）。 */
function __tmcMouseHooked() {
	var devices = __tmcDevices(__tmcVm);
	return !!(devices && devices.mouse && devices.mouse.__tmcHooked === true);
}

/**
 * 「停止全部」的累计次数。
 *
 * <p>脚本执行「停止全部」时，scratch-vm 会清空 {@code runtime.threads} 并发出
 * {@code PROJECT_STOP_ALL}，但宿主侧没有任何订阅点——线程没了，「走向」会话与
 * 脚本按下的前进键却还在每 tick 驱动，表现为「脚本已停，人还在走」。
 * 这里只做计数，由 Java 侧每 tick 取走并决定收尾。</p>
 */
var __tmcProjectStops = 0;

/**
 * 订阅 {@code PROJECT_STOP_ALL}。
 *
 * <p>要防重入：{@code __tmcSetVm} 在冒烟测试里会被多次调用，重复 {@code on} 会让
 * 同一个事件被计多次数。</p>
 */
function __tmcHookProjectStop(virtualMachine) {
	var runtime = virtualMachine && virtualMachine.runtime;
	if (!runtime || runtime.__tmcStopHooked) {
		return;
	}
	runtime.__tmcStopHooked = true;
	runtime.on('PROJECT_STOP_ALL', function () {
		__tmcProjectStops++;
	});
}

/** 取走自上次调用以来「停止全部」发生的次数。 */
function __tmcTakeProjectStops() {
	var count = __tmcProjectStops;
	__tmcProjectStops = 0;
	return count;
}

function __tmcSetVm(virtualMachine) {
	__tmcVm = virtualMachine;
	// 先挂钩再装键盘/鼠标：greenFlag 内部会 stopAll，计数必须在宿主清零前就位
	__tmcHookProjectStop(virtualMachine);
	__tmcInstallKeyboard(virtualMachine);
	__tmcInstallMouse(virtualMachine);
	__tmcInstallUserData(virtualMachine);
	__tmcInstallAsk(virtualMachine);
	__tmcInstallMonitors(virtualMachine);
}

/** 预先登记扩展，避免 loadProject 走浏览器 Worker 路径。 */
function __tmcRegisterExtension() {
	var manager = __tmcVm.extensionManager;
	var serviceName = manager._registerInternalExtension(Scratch.__instance);
	manager._loadedExtensions.set(__tmcInfo.id, serviceName);
	manager._registerExtensionInfo(serviceName, __tmcInfo);
}

/** 占位扩展的 info：没有任何积木，只用来让 {@code isExtensionLoaded} 为真。 */
function __tmcStubInfo(id) {
	return {id: id, name: id, blocks: []};
}

/**
 * 给「宿主没实现」的扩展登记一个占位实例。
 *
 * <p>不加这一步，scratch-vm 的 {@code installTargets} 会认为该扩展没加载，
 * 转而用 {@code new Worker("./extension-worker.js")} 去拉 {@code extensionURLs} 里的地址。
 * Rhino 没有 Worker，那个 Promise 必然被拒，{@code loadProject} 整体失败——玩家看到的是
 * 「✕ 工程载入失败」，而不是「某个积木不生效」。这是最容易让人以为模组坏了的一种失败。</p>
 *
 * <p>占位实例只做一件事：让 {@code isExtensionLoaded} 为真，从而跳过 Worker 路径。
 * 该扩展的积木没有原始实现，走到时返回空值，其余积木照常运行。</p>
 *
 * @returns {boolean} 本次是否真的登记了（已加载过的返回 false）
 */
function __tmcStubExtension(id) {
	var manager = __tmcVm.extensionManager;
	if (!id || manager.isExtensionLoaded(id)) {
		return false;
	}
	var info = __tmcStubInfo(id);
	var serviceName = manager._registerInternalExtension({
		getInfo: function () {
			return info;
		}
	});
	manager._loadedExtensions.set(id, serviceName);
	manager._registerExtensionInfo(serviceName, info);
	print('[vm] 未支持的扩展「' + id + '」已按占位登记：其积木返回空值，其余脚本照常运行');
	return true;
}

/** 工程 {@code extensions} 里声明、但宿主没实现的扩展。 */
function __tmcRegisterUnknownExtensions(json) {
	var ids = json && json.extensions;
	if (!ids || !ids.length) {
		return;
	}
	for (var i = 0; i < ids.length; i++) {
		__tmcStubExtension(ids[i]);
	}
}

/**
 * 兜住「只出现在积木 opcode 里、没有写进 {@code extensions} 数组」的未知前缀。
 *
 * <p><b>为什么单靠 {@code __tmcRegisterUnknownExtensions} 不够</b>：scratch-vm 的
 * {@code installTargets} 不读 {@code extensions} 数组，它是逐个积木调
 * {@code getExtensionIdForOpcode(opcode)} 反推扩展 id，再对未加载的 id 调
 * {@code loadExtensionURL()}。所以 {@code logic_boolean} 这种「前缀不在核心表里、
 * 清单里又没声明」的积木，会直接落到 Worker 分支把整个工程带崩——报错还是
 * {@code Worker is not defined}，与真实原因毫无关系。</p>
 *
 * <p><b>为什么拦 {@code loadExtensionURL} 而不是扫 opcode</b>：能走到这里的 id，
 * 已经由 VM 自己判定为「非核心前缀且未加载」，不需要在这里维护一份核心前缀白名单
 * （白名单一旦漏项就会误判 {@code operator}/{@code control}，后果更严重）；
 * 顺带也覆盖了 sb3 的数组简写形态与运行期一切加载路径。</p>
 *
 * <p><b>代价</b>：未知扩展的积木执行时返回空值（与 KN-05 既有语义一致），
 * 并在日志里点名是哪个扩展。宿主不联网加载扩展，因此永久接管该入口是安全的；
 * 原实现保留在 {@code __tmcOriginalLoadExtensionURL} 便于排查。</p>
 */
function __tmcGuardUnknownExtensionLoads() {
	var manager = __tmcVm.extensionManager;
	if (!manager || manager.__tmcLoadGuard) {
		return;
	}
	manager.__tmcLoadGuard = true;
	manager.__tmcOriginalLoadExtensionURL = manager.loadExtensionURL;
	manager.loadExtensionURL = function (id) {
		__tmcStubExtension(id);
		return Promise.resolve();
	};
}

function __tmcLoadProject(json) {
	// 宿主传进来的是 project.json 的**文本**（RhinoVm.loadProject 的入参），
	// 直接读 .extensions 会永远是 undefined。这里解析一次只为拿到扩展声明，
	// 交给 VM 的仍是原始入参——不改变载入路径的任何语义。
	var project = json;
	if (typeof json === 'string') {
		try {
			project = JSON.parse(json);
		} catch (e) {
			project = null;
		}
	}
	__tmcRegisterUnknownExtensions(project);
	// 必须早于 loadProject：installTargets 在 loadProject 内部同步推导扩展 id
	__tmcGuardUnknownExtensionLoads();
	return __tmcVm.loadProject(json);
}

function __tmcStep() {
	__tmcFlushAnswer();
	__tmcPumpPromises();
	__tmcVm.runtime._step();
}

function __tmcSetBudget(ms) {
	__tmcVm.runtime.currentStepTime = ms;
}

function __tmcGreenFlag() {
	__tmcVm.greenFlag();
}

function __tmcStartHat(opcode, matchValue) {
	return __tmcVm.runtime.startHats(opcode, matchValue || null);
}

/**
 * 带单个匹配字段的触发：{@code fieldName} 为空表示不带匹配条件。
 *
 * <p><b>带参数时为什么不用 {@code runtime.startHats}</b>：实测（{@code vmScreenHat}）
 * 同一工程里无参数的 {@code whenDamaged} 能起线程，带 {@code SCREEN} 字段的
 * {@code whenScreenOpen} 起 0 个——压缩版 VM 对「带参数的扩展帽子」的字段匹配不可用，
 * 且失败时没有任何异常，表现就是「打开了界面但脚本没反应」。
 * 这里照 {@code __tmcStartHatFiltered} 的既有做法自建：遍历各目标的顶层块，
 * 只比字段/输入里的字面量，并跳过已在运行的同一顶帽子。</p>
 *
 * <p>{@code fieldName} 为空时仍走 {@code startHats}：那是「当受伤 / 当死亡」这类
 * 无参数帽子，实测那条路是通的。</p>
 */
function __tmcStartHatField(opcode, fieldName, value) {
	if (!fieldName) {
		return __tmcVm.runtime.startHats(opcode, null);
	}
	var runtime = __tmcVm.runtime;
	var want = String(value);
	// 返回**数组**而不是数字：RhinoVm.threadCountOf 读的是结果的 .length，
	// 返回数字会被当成「起了 0 个」。这是本轮踩到的坑，别再改回计数。
	var started = [];
	for (var t = 0; t < runtime.targets.length; t++) {
		var target = runtime.targets[t];
		var blocks = target.blocks;
		if (!blocks || !blocks._blocks) {
			continue;
		}
		var all = blocks._blocks;
		for (var id in all) {
			var block = all[id];
			if (!block || block.opcode !== opcode || !block.topLevel) {
				continue;
			}
			var actual = __tmcReadInput(blocks, block, fieldName);
			// null 表示槽里接了变量或表达式，静态读不出：按「不匹配」处理，不猜
			if (actual === null || String(actual) !== want) {
				continue;
			}
			if (__tmcHatBusy(runtime, target, id)) {
				continue;
			}
			var pushed = runtime._pushThread(id, target);
			// 这个构建里 _pushThread 可能不返回线程（被包了一层），入队结果仍然算数
			started.push(pushed || true);
		}
	}
	return started;
}

/** 同一顶帽子在 target 上是否已有未结束的线程（status 4 = DONE）。 */
function __tmcHatBusy(runtime, target, id) {
	for (var i = 0; i < runtime.threads.length; i++) {
		var thread = runtime.threads[i];
		if (thread.target === target && thread.topBlock === id && thread.status !== 4) {
			return true;
		}
	}
	return false;
}

/** 取字段文本：兼容 {name,value,id} 对象与 [value, id] 数组两种形态。 */
function __tmcFieldText(block, name) {
	var field = block.fields && block.fields[name];
	if (!field) {
		return null;
	}
	if (typeof field === 'object' && field.value !== undefined) {
		return String(field.value);
	}
	if (field.length !== undefined && field.length >= 1) {
		return String(field[0]);
	}
	return String(field);
}

/** 读取积木某个参数槽的文本：优先 fields，其次 [1,[10,"x"]] 与 [1,"blockId"] 两种输入形态。 */
/**
 * 读取积木某个参数槽的文本。
 *
 * <p>要同时兼容两种形态：</p>
 * <ul>
 *   <li><b>原始 JSON</b>：{@code [1, [10, "文字"]]} 或 {@code [1, "blockId"]}；</li>
 *   <li><b>VM 运行期</b>：{@code {name, block, shadow}}——sb3 载入后输入会被改写成这个对象，
 *       字面量本身则变成一个独立的替身积木，值放在它的 {@code fields.VALUE} 里。</li>
 * </ul>
 *
 * <p>只认字面量。变量或表达式无法静态求值，返回 {@code null} 表示「不知道」，
 * 由调用方决定不要拿它做过滤——返回空串会被当成「关键词为空 ⇒ 匹配全部」，
 * 那正是「说一次却什么都触发」的来源。</p>
 */
function __tmcReadInput(blocks, block, name) {
	var direct = __tmcFieldText(block, name);
	if (direct !== null) {
		return direct;
	}
	var input = block.inputs && block.inputs[name];
	if (!input) {
		return '';
	}

	// 运行期对象形态 {name, block, shadow}：block 与 shadow 不同，说明槽里接了
	// 变量或表达式，静态读不出值——返回 null 让调用方别拿它当关键词。
	if (input.block !== undefined) {
		if (input.block !== input.shadow) {
			return null;
		}
		return __tmcShadowText(blocks, input.block);
	}

	// 原始 JSON 形态 [1, [10, "文字"]] 或 [1, "blockId"]
	var value = input[1];
	if (typeof value === 'string') {
		return __tmcShadowText(blocks, value);
	}
	if (value && value.length >= 2) {
		return String(value[1] === null || value[1] === undefined ? '' : value[1]);
	}
	return '';
}

/**
 * 读替身积木里的字面量。
 *
 * <p>替身按类型把值放在不同字段上：文本是 {@code TEXT}、数字是 {@code NUM}，
 * 变量是 {@code VARIABLE}（存的是名字，不是值——所以变量永远不会走到这里）。</p>
 */
function __tmcShadowText(blocks, id) {
	var inner = blocks._blocks && blocks._blocks[id];
	if (!inner) {
		return '';
	}
	var byValue = __tmcFieldText(inner, 'VALUE');
	if (byValue !== null) {
		return byValue;
	}
	var byText = __tmcFieldText(inner, 'TEXT');
	if (byText !== null) {
		return byText;
	}
	var byNumber = __tmcFieldText(inner, 'NUM');
	if (byNumber !== null) {
		return byNumber;
	}
	if (inner.fields) {
		for (var key in inner.fields) {
			var text = __tmcFieldText(inner, key);
			if (text !== null) {
				return text;
			}
		}
	}
	return '';
}

/**
 * 按输入内容过滤后再触发帽子。
 *
 * <p>{@code runtime.startHats} 的字段匹配只认 field，而扩展把「当聊天包含」的关键词
 * 声明成 input，因此不能用它做过滤。这里自己遍历顶层块、读输入值、按需 pushThread。</p>
 *
 * <p>{@code mode} 决定「关键词读不出来时」怎么办：</p>
 * <ul>
 *   <li>{@code "any"}：放行。玩家聊天通道用它——单人/离线服的历史行为是「空关键词即全匹配」，
 *       收紧会改变既有工程的语义。</li>
 *   <li>{@code "keyword"}：跳过。服务端消息通道用它，因为那个通道里混着插件广告与倒计时，
 *       只有能确定关键词的帽子才允许启动，否则每个广告都会把脚本拉起来。</li>
 * </ul>
 *
 * <p>「读不出来」含三种情况：关键词为空、槽里接的是变量、槽里接的是复合表达式。
 * 其中<b>直接变量</b>会被 {@link __tmcResolveKeyword} 求值，属于「读得出来」。</p>
 */
function __tmcStartHatFiltered(opcode, inputName, matchText, mode) {
	var started = 0;
	var runtime = __tmcVm.runtime;
	var targets = runtime.targets;
	var needle = matchText === null || matchText === undefined ? null : String(matchText);
	var allowAny = mode !== 'keyword';
	for (var t = 0; t < targets.length; t++) {
		var target = targets[t];
		var blocks = target.blocks;
		if (!blocks || !blocks._blocks) {
			continue;
		}
		var all = blocks._blocks;
		for (var id in all) {
			var block = all[id];
			if (!block || block.opcode !== opcode || !block.topLevel) {
				continue;
			}
			if (inputName && needle !== null) {
				var keyword = __tmcResolveKeyword(runtime, target, blocks, block, inputName);
				if (!keyword.known || keyword.value === '') {
					// 读不出或为空：mode 允许就当「匹配全部」，否则这一顶帽子本轮不启动
					if (!allowAny) {
						continue;
					}
				} else if (needle.indexOf(keyword.value) < 0) {
					continue;
				}
			}
			// 同一顶块已有线程在跑则跳过，避免聊天连发时叠加
			if (__tmcHatBusy(runtime, target, id)) {
				continue;
			}
			var pushed = runtime._pushThread(id, target);
			if (!pushed) {
				// 这个构建里 _pushThread 不返回线程（压缩版把它包了一层），
				// 但它内部是 push 到 threads 末尾，取末尾即刚入队的那一个
				pushed = runtime.threads[runtime.threads.length - 1];
			}
			if (pushed && needle !== null) {
				// 把触发消息挂在线程自己身上：线程下一帧才执行，中间到达的消息会改写
				// ChatState 的全局槽，读的时候就会串到别人的话上去（实测过）。
				pushed.tmcChat = needle;
			}
			started++;
		}
	}
	return started;
}

/**
 * 当前线程携带的聊天消息；不是聊天触发的线程返回 {@code null}。
 *
 * <p><b>为什么需要</b>：聊天事件的处理顺序是「先写全局槽，再入队线程」，而线程要下一帧才
 * 执行。中间任何一条消息（另一个玩家的、系统通道的插件广告）都会改写全局槽，脚本读到的
 * 就是别人的话——实测过：A 触发帽子、B 在中间到达，线程读到的是 B。</p>
 *
 * <p>所以入队时把消息挂到线程对象上（{@code thread.tmcChat}），读的时候优先取它。
 * 线程对象是每个脚本实例独有的，不会被任何人改写，等于给这条消息做了一份私有副本。</p>
 *
 * <p>标签不跨线程传递：广播派生的线程、绿旗线程都没有副本，只能回落到全局槽
 * （{@code 最近的聊天}）或空串（{@code 触发我的聊天}）。</p>
 */
function __tmcThreadChat(util) {
	if (!util || !util.thread) {
		return null;
	}
	var value = util.thread.tmcChat;
	return value === undefined || value === null ? null : String(value);
}

/**
 * 解析「当聊天包含」的关键词，返回 {@code {known, value}}。
 *
 * <p>{@code known === false} 表示宿主侧无法确定关键词，由调用方决定放不放行。</p>
 *
 * <p>只认两种来源：字面量（{@link __tmcReadInput}）与<b>直接接进槽里的变量</b>。
 * 复合表达式（{@code 连接 a 和 b} 之类）不求值——那需要一个真实线程走 scratch-vm 的
 * 求值器，本版 VM 没有暴露 {@code getInputValue}；自行实现等于复制一遍运算语义，
 * 一旦与 VM 不一致就是「关键词明明命中却不触发」，比不触发更难查。</p>
 */
function __tmcResolveKeyword(runtime, target, blocks, block, inputName) {
	var literal = __tmcReadInput(blocks, block, inputName);
	if (literal !== null) {
		return {known: true, value: literal};
	}
	var reporter = __tmcReporterBlock(blocks, block, inputName);
	if (reporter && reporter.opcode === 'data_variable') {
		var value = __tmcVariableText(runtime, target, reporter.fields && reporter.fields.VARIABLE);
		if (value !== null) {
			return {known: true, value: value};
		}
	}
	return {known: false, value: ''};
}

/**
 * 取输入槽里接的那块积木（可能是变量/表达式 reporter）。
 *
 * <p>两种形态都要认：运行期的 {@code {block: id}} 与原始 JSON 的 {@code [3, "id", ...]}。
 * 槽里只有替身积木时它和 shadow 是同一块，说明是字面量，这里不该被调到。</p>
 */
function __tmcReporterBlock(blocks, block, inputName) {
	var input = block.inputs && block.inputs[inputName];
	if (!input) {
		return null;
	}
	var id = null;
	if (input.block !== undefined) {
		id = input.block;
	} else if (typeof input[1] === 'string') {
		id = input[1];
	}
	if (!id || !blocks._blocks) {
		return null;
	}
	return blocks._blocks[id] || null;
}

/**
 * 读变量当前值，读不到返回 {@code null}。
 *
 * <p>作用域要依次找：先本角色，再舞台——sb3 里变量通常定义在舞台上，角色只是引用，
 * 只在 {@code target.variables} 里找会漏掉绝大多数工程。</p>
 *
 * <p>值可能是任何类型（数字、布尔）：一律转字符串，因为比较用的是
 * {@code indexOf}，非字符串会抛。</p>
 */
function __tmcVariableText(runtime, target, field) {
	if (!field) {
		return null;
	}
	var name = field.name !== undefined ? field.name : field[0];
	var id = field.id !== undefined ? field.id : field[1];
	var owners = [target];
	try {
		var stage = runtime.getTargetForStage();
		if (stage && stage !== target) {
			owners.push(stage);
		}
	} catch (e) {
		// 没有舞台（冒烟测试的极简工程）就只在角色里找
	}
	for (var o = 0; o < owners.length; o++) {
		var vars = owners[o] && owners[o].variables;
		if (!vars) {
			continue;
		}
		var entry = id === undefined ? null : vars[id];
		if (!entry && name !== undefined) {
			for (var key in vars) {
				var candidate = vars[key];
				if (candidate && candidate.type !== 'list' && candidate.name === name) {
					entry = candidate;
					break;
				}
			}
		}
		if (!entry || entry.type === 'list') {
			continue;
		}
		var value = entry.value;
		return value === undefined || value === null ? '' : String(value);
	}
	return null;
}

function __tmcBlockCount() {
	return __tmcInfo.blocks.length;
}

function __tmcThreadCount() {
	return __tmcVm.runtime.threads.length;
}

/** 读取变量值：全局在 Stage 上，局部在各自的 target 上，这里全部遍历一遍。 */
function __tmcGetVar(name) {
	var targets = __tmcVm.runtime.targets;
	for (var t = 0; t < targets.length; t++) {
		var vars = targets[t].variables;
		for (var id in vars) {
			if (vars[id].name === name) {
				return vars[id].value;
			}
		}
	}
	return null;
}

/** 变量快照，格式 {@code 名字=值} 用分号分隔，供运行时面板显示。 */
function __tmcDumpVars() {
	var parts = [];
	var targets = __tmcVm.runtime.targets;
	for (var t = 0; t < targets.length; t++) {
		var vars = targets[t].variables;
		for (var id in vars) {
			parts.push(vars[id].name + '=' + vars[id].value);
		}
	}
	return parts.join(';');
}

/**
 * 各扩展积木的参数名清单（按占位符出现顺序）。
 *
 * <p>积木方法体转发到 Java 时，实参的<b>位置</b>由这里决定：Java 侧按位置取
 * {@code args.<名字>}。参数名来自积木显示文本里的 {@code [NAME]} 占位符——
 * 这是唯一与 {@code arguments} 一一对应且顺序可靠的来源（对象 key 顺序在 ES5 里不保证）。</p>
 *
 * <p>代价是：改写显示文本时若动了占位符的拼写或顺序，实参会静默错位，
 * 不报错、只是语义偏移。宿主侧用本函数做交叉校验（见 {@code RhinoVm.argsSelfTest}），
 * 占位符被破坏时能立刻发现。</p>
 */
function __tmcArgNamesDump() {
	var list = [];
	for (var k = 0; k < __tmcInfo.blocks.length; k++) {
		var b = __tmcInfo.blocks[k];
		list.push(b.opcode + '=' + (__tmcOrder[b.opcode] || []).join(','));
	}
	return list.join(';');
}

/**
 * 本扩展声明的全部 opcode（逗号分隔），供宿主做一致性自检。
 *
 * <p>宿主拿它和 {@code Sb3Mapping} 里的 opcode 集合比对：
 * 少的是「扩展没重新加载」，多的是「模组版本比扩展旧」。
 * 两种都会让积木静默失效，所以启动时就要说清楚。</p>
 */
function __tmcExtensionOpcodes() {
	var names = [];
	for (var i = 0; i < __tmcInfo.blocks.length; i++) {
		if (__tmcInfo.blocks[i].opcode) {
			names.push(__tmcInfo.blocks[i].opcode);
		}
	}
	return names.join(',');
}

/**
 * 读取所有角色的当前气泡（「说 / 思考」积木的结果），返回 JSON 数组。
 *
 * <p>气泡状态由 scratch-vm 存在每个 target 的 customState['Scratch.looks'] 里，
 * 其中 usageId 每次说话都会变——用它判断「是不是新的一句」，比比对文本可靠
 * （同一句话连说两次也能识别）。</p>
 */
function __tmcSpeech() {
	var out = [];
	var targets = __tmcVm.runtime.targets;
	for (var t = 0; t < targets.length; t++) {
		var target = targets[t];
		if (!target || typeof target.getCustomState !== 'function') {
			continue;
		}
		var state = target.getCustomState('Scratch.looks');
		if (!state || !state.text) {
			continue;
		}
		out.push({
			name: target.getName(),
			text: String(state.text),
			think: state.type === 'think',
			id: String(state.usageId || '')
		});
	}
	return JSON.stringify(out);
}

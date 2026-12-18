/* turbomc 的 VM 引导脚本（Rhino 侧）：把扩展积木方法替换为转发到 Java 动作层，并暴露 __tmc* 入口；参数顺序取自显示文本里的 [NAME] 占位符。 */

if (!Scratch || !Scratch.__instance) {
	throw new Error('TurboMC 扩展未注册：检查 scratch-globals.js 与扩展的加载顺序');
}

var __tmcInfo = Scratch.__instance.getInfo();

/** 桥返回值归一化为 JS 原始布尔：原生 boolean 直接返回，包装对象按字符串兜底。 */
function __tmcAsBoolean(value) {
	if (value === true || value === false) {
		return value;
	}
	return String(value) === 'true';
}

/** 布尔归一化自检：断言归一化确实装到了积木上（__tmcBooleanBlocks），并覆盖原生布尔与包装对象两种输入。 */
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

/* 覆盖方法体：帽子积木补恒真实现（startHats 会调用其方法）；其余按 __tmcOrder 顺序转发；布尔结果归一化为原生布尔；有等待帧数时返回 Promise。 */

/** 已识别为布尔积木的数量，供自检断言归一化确实装上（scratch-globals 垫片的 blockType 是小写 boolean）。 */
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
			// 桥只认 CSV 字符串：参数名在安装期拼好，运行期不再每块建数组、join
			var intoVarAll = __tmcOrder[block.opcode] || [];
			var valueNames = [];
			for (var n = 0; n < intoVarAll.length; n++) {
				if (intoVarAll[n] !== 'VAR') {
					valueNames.push(intoVarAll[n]);
				}
			}
			var intoVarNames = valueNames.join(',');
			Scratch.__instance[block.opcode] = function (args) {
				var value = __tmcApi().call(intoVarSource, intoVarNames, args);
				__tmcSetVariable(__tmcNameArg(args ? args.VAR : undefined), value);
				return undefined;
			};
			return;
		}
		// 桥的入参是 CSV 字符串：opcode 与参数名都在安装期算好，避免运行期每块都做
		// 字符串拼接和「JS 数组 → 字符串」转换（Rhino 每块各一次，密集循环下很显眼）
		var bridgeOpcode = 'turbomc_' + block.opcode;
		var bridgeNames = names.join ? names.join(',') : String(names || '');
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
			var result = __tmcApi().call(bridgeOpcode, bridgeNames, args);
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

/** 把「按下 [键]?」接到宿主：游戏内无 DOM 键盘事件，覆写设备实例的 ioQuery 方法，不改 vm.es5.js。 */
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

/** 把「询问并等待」接到宿主：VM emit QUESTION 弹窗、ANSWER 回填；null 表示无待提问（忽略），空串表示角色可见但仍需输入框。 */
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
/** 读取列表内容（JSON 数组）供 HUD 显示：变量与列表统一存于 target.variables，按 type 区分，不能只遍历 target.lists。 */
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

/** 「停止全部」累计次数：runtime.stopAll 清空线程但宿主无订阅点，由 Java 侧每 tick 取走并收尾。 */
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

/** 给宿主未实现的扩展登记占位实例，让 isExtensionLoaded 为真，跳过 Rhino 不支持的 Worker 加载路径；返回本次是否登记。 */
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

/** 拦截 loadExtensionURL 兜住未声明的未知扩展前缀，避免 installTargets 走 Worker 分支带崩工程；未知扩展积木返回空值并记日志，原实现保留在 __tmcOriginalLoadExtensionURL。 */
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

/** 带单个匹配字段的帽子触发：fieldName 非空时自建遍历比字面量并跳过运行中同帽（压缩版 startHats 带参数匹配会静默失败），为空时仍走 startHats。 */
function __tmcStartHatField(opcode, fieldName, value) {
	if (!fieldName) {
		return __tmcVm.runtime.startHats(opcode, null);
	}
	var runtime = __tmcVm.runtime;
	var want = String(value);
	// 返回**数组**而不是数字：RhinoVm.threadCountOf 读的是结果的 .length，
	// 返回数字会被当成「起了 0 个」，别再改回计数。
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
/** 读积木参数槽的字面量文本（兼容原始 JSON 与运行期 {name,block,shadow} 两种形态）；变量或表达式返回 null（不可当成空串）。 */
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

/** 按输入内容过滤后触发帽子（startHats 只认 field）；mode="any" 读不出关键词时放行（玩家通道），"keyword" 跳过（服务端通道防广告刷屏）。 */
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
					// 读不出或为空：mode 允许就当「匹配全部」，否则这一顶帽子本次不启动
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

/** 当前线程携带的聊天消息（入队时挂到 thread.tmcChat），否则返回 null；避免下一帧执行前被全局槽里的其他消息覆盖。 */
function __tmcThreadChat(util) {
	if (!util || !util.thread) {
		return null;
	}
	var value = util.thread.tmcChat;
	return value === undefined || value === null ? null : String(value);
}

/** 解析聊天关键词为 {known,value}：只认字面量与直接接槽的变量，复合表达式不求值（known=false 交调用方决定）。 */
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

/** 读变量当前值（先本角色再舞台），读不到返回 null；一律转字符串以便 indexOf 比较。 */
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

/** 各扩展积木的参数名清单（按 [NAME] 占位符顺序）：决定转发到 Java 时的实参位置；由 RhinoVm.argsSelfTest 交叉校验。 */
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

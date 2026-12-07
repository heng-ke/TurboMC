// 控制面板分页回归：四页切换、固定区不随页消失、切页不发请求。
//
// 控制区的白名单字段从 5 个扩到 20 个后，一屏铺完会遮住积木区。分页是纯前端行为，
// 但三件事很容易在改动里坏掉：① tab 少一页；② 切页把「开始/停止」一起画掉；
// ③ 为了切页误发 config 请求。这个探针在 Node 里用最小 DOM 桩把这三条钉住。
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const FILE = path.resolve(__dirname, '../../turbowarp/turbomc-extension.js');
const code = fs.readFileSync(FILE, 'utf8');

function makeEl(tag) {
	const el = {
		tagName: tag,
		style: {},
		children: [],
		value: '',
		type: '',
		_handlers: {},
		appendChild(c) {
			el.children.push(c);
			c.parentElement = el;
			return c;
		},
		removeChild(c) {
			el.children = el.children.filter((x) => x !== c);
			return c;
		},
		setPointerCapture() {},
		removeEventListener(type, fn) {
			el._handlers[type] = (el._handlers[type] || []).filter((x) => x !== fn);
		},
		dispatch(type, event) {
			(el._handlers[type] || []).forEach((fn) => fn(event));
		},
		addEventListener(type, fn) {
			(el._handlers[type] = el._handlers[type] || []).push(fn);
		},
		click() {
			(el._handlers.click || []).forEach((fn) => fn());
		},
		getBoundingClientRect() {
			return {left: 0, top: 0, width: 480, height: 360};
		}
	};
	// 真实 DOM 里给 textContent 赋值会**替换全部子节点**；桩若只存字符串，
	// renderPanel 的 `body.textContent = ''` 就不清空 children，旧页控件会一直留在树上。
	let text = '';
	Object.defineProperty(el, 'textContent', {
		get() {
			return text;
		},
		set(value) {
			text = value === null || value === undefined ? '' : String(value);
			el.children = [];
		}
	});
	return el;
}

const body = makeEl('body');
// 密钥留空：面板的展开状态是 `!config.key`，填过密钥默认折叠——控制区在折叠态不渲染，
// 探针要测的正是展开后的分页。
const store = {
	'turbomc.remote.v1': JSON.stringify({mode: 'control', address: '127.0.0.1', port: 35671, key: ''})
};

class FakeWS {
	constructor(url) {
		this.url = url;
		this.readyState = 1;
		this.sent = [];
		FakeWS.instances.push(this);
	}
	send(data) {
		this.sent.push(data);
	}
	close() {
		this.readyState = 3;
		this.closed = true;
	}
}
FakeWS.instances = [];

const Sandbox = {
	extensions: {unsandboxed: true, register(e) { Sandbox._ext = e; }},
	BlockType: {BUTTON: 'button', COMMAND: 'command', BOOLEAN: 'boolean', REPORTER: 'reporter', LABEL: 'label', HAT: 'hat'},
	ArgumentType: {STRING: 'string', NUMBER: 'number', BOOLEAN: 'boolean', ANGLE: 'angle', COLOR: 'color', NOTE: 'note'},
	vm: {runtime: {targets: [], threads: [], startHats() {}, _pushThread() {}}}
};

const ctx = {
	Scratch: Sandbox,
	document: {body, createElement: makeEl, getElementById: () => null},
	window: {top: {}, alert() {}, innerWidth: 1200, innerHeight: 800, addEventListener() {}},
	navigator: {language: 'zh-cn', userAgent: 'test'},
	localStorage: {getItem: (k) => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); }},
	console: {log() {}, warn() {}, info() {}, error: console.error},
	performance: {now: () => Date.now()},
	setTimeout,
	clearTimeout,
	setInterval,
	clearInterval,
	WebSocket: FakeWS,
	isSecureContext: true
};

vm.runInNewContext(code, ctx);

let failures = 0;
const check = (ok, label, detail) => {
	console.log((ok ? 'PASS ' : 'FAIL ') + label + (detail === undefined ? '' : '  → ' + detail));
	if (!ok) failures++;
};

function findAll(el, predicate, out) {
	const hits = out || [];
	if (!el) {
		return hits;
	}
	if (predicate(el)) {
		hits.push(el);
	}
	for (const child of el.children || []) {
		findAll(child, predicate, hits);
	}
	return hits;
}

const findText = (text) => {
	const hit = findAll(body, (el) => el.textContent === text);
	return hit.length ? hit[0] : null;
};
const findButton = (text) => {
	const hit = findAll(body, (el) => el.tagName === 'button' && el.textContent === text);
	return hit.length ? hit[0] : null;
};
const findInputByLabel = (label) => {
	// field(label, …) 的结构：div > span(label) + input
	const span = findText(label);
	if (!span || !span.parentElement) {
		return null;
	}
	const input = (span.parentElement.children || []).find((c) => c.tagName === 'input');
	return input || null;
};

const values = {
	masterEnabled: true, scriptEngineEnabled: true, scratchVmBudgetMs: 8,
	reloadIntervalMs: 2000, monitorListItems: 8, hudOffsetX: 4, hudOffsetY: 4,
	autoReload: true, keepRunningWhenUnfocused: true, disableEngineOnExit: true,
	// 寻路
	pathArriveHorizontal: 0.3, pathArriveVertical: 0.6, pathNodeReach: 0.35,
	pathAccuracy: 0, pathStandTurnDeg: 30, pathEffort: 'heavy', pathMaxDistance: 128,
	// 聊天
	chatIntervalTicks: 3, chatMaxSegments: 8, chatFromServerMessages: true,
	chatServerAnyMatch: true, autoRespawn: false,
	// 显示
	hudMaxBubbles: 3, hudBubbleHoldMs: 5000, frameMaxBoxes: 128, frameLineWidth: 2,
	waitInSeconds: true, showPath: true, showPathHud: true, showActionStats: false,
	guiReflectLabels: false, aiHudHoldSeconds: 5, aiHudMaxRows: 2, aiHudReplyChars: 24,
	// 无人值守
	unattendedEnabled: true, unattendedPack: 'pack.sb3', unattendedOnHalt: 'stop',
	unattendedMaxRestarts: 3, unattendedBackoffMs: 5000,
	// 远程
	devEnabled: true, devEnabledAuto: false, devPort: 24672, devBindAddress: '127.0.0.1',
	devInstanceName: '', devTokenSet: true, devToken: '',
	devHeadlessDetect: 'auto', devAutoEnableOnHeadless: true,
	// AI
	aiBaseUrl: 'http://127.0.0.1:11434/v1', aiModel: 'qwen', aiApiKeySet: true, aiApiKey: '',
	aiTemperature: 0.7, aiMaxTokens: 300, aiTimeoutMs: 30000, aiHistoryTurns: 8,
	aiMaxConcurrent: 2,
	packs: [{name: 'pack.sb3', display: '测试包', enabled: true}]
};

setTimeout(() => {
	const ext = Sandbox._ext;

	ext.openRemotePanel();
	check(!!findButton('连接'), '面板出现「连接」按钮');
	findButton('连接').click();
	const ws = FakeWS.instances[0];
	check(!!ws, '点击后创建了 WebSocket', ws && ws.url);
	if (!ws) {
		console.log('\n失败 1 项');
		process.exit(1);
	}

	ws.onopen();
	ws.onmessage({data: JSON.stringify({
		t: 'welcome', instance: 'run', world: 'minecraft:overworld',
		mode: 'control', snapshotSchema: 8,
		opcodes: [],
		hats: []
	})});

	// 控制模式握手后会主动拉一次 config/engine；回执触发面板重画
	const sentAfterHello = ws.sent.length;
	ws.onmessage({data: JSON.stringify({
		t: 'config_state', id: 'boot', ok: true, values: values
	})});
	ws.onmessage({data: JSON.stringify({
		t: 'engine', id: 'boot', ok: true, result: 'on',
		state: {status: 'RUNNING', text: '运行中', pack: 'pack.sb3', scripts: 2}
	})});

	setTimeout(() => {
		// 1) 七个 tab 都在
		for (const label of ['引擎', '寻路', '聊天', '显示', '自愈', '远程', 'AI']) {
			check(!!findButton(label), '分页标签存在：' + label);
		}

		// 2) 固定区：状态与启停在每一页都要在
		check(!!findButton('开始') && !!findButton('停止') && !!findButton('重启'),
			'启停按钮固定在分页上方');
		check(!!findText('引擎：运行中 · pack.sb3 · 2 个脚本'), '引擎状态行显示服务端回执');

		// 3) 默认页 = 引擎页
		check(!!findText('包'), '默认引擎页显示「包」选择');
		check(!!findInputByLabel('预算ms'), '引擎页含 VM 预算');
		check(!!findText('退出关'), '引擎页含「退出关」策略');

		// 4) 寻路页：四组数值 + 搜索强度
		findButton('寻路').click();
		check(!!findInputByLabel('水平') && !!findInputByLabel('推进'), '寻路页显示水平半径与节点推进');
		check(!!findInputByLabel('A*容差') && !!findInputByLabel('最远'), '寻路页显示 A* 容差与最远距离');
		check(!!findText('搜索强度'), '寻路页显示搜索强度');

		// 5) 聊天页：发送节流与两个来源开关
		findButton('聊天').click();
		check(!!findInputByLabel('间隔tick') && !!findInputByLabel('段数'), '聊天页显示间隔与段数');
		check(!!findText('服务端消息') && !!findText('任意匹配'), '聊天页显示两个来源开关');
		check(!!findText('自动重生'), '聊天页显示自动重生');

		// 6) 显示页：HUD 偏移、气泡、画框与 AI HUD
		findButton('显示').click();
		check(!!findInputByLabel('HUDx') && !!findInputByLabel('气泡数'), '显示页显示 HUD 偏移与气泡数');
		check(!!findInputByLabel('框上限') && !!findInputByLabel('线宽'), '显示页显示画框上限与线宽');
		check(!!findInputByLabel('AI停留s') && !!findInputByLabel('AI预览字'),
			'显示页显示 AI HUD 参数');

		// 7) 切到「自愈」：出现重启次数，且不发请求
		const beforeSwitch = ws.sent.length;
		findButton('自愈').click();
		check(!!findInputByLabel('重启次'), '自愈页显示「重启次」');
		check(!findText('包'), '自愈页不再渲染引擎页的「包」');

		// 8) 切到「远程」：监听参数、令牌与无头策略
		findButton('远程').click();
		check(!!findInputByLabel('端口') && !!findInputByLabel('绑定'), '远程页显示端口与绑定');
		check(!!findInputByLabel('实例名') && !!findInputByLabel('令牌'), '远程页显示实例名与令牌');
		check(!!findText('无头检测') && !!findText('自动开桥'), '远程页显示无头检测与自动开桥');
		check(!!findText('令牌已设置（不回显）；填写新值会断开现有连接'), '远程页显示令牌已设置状态');

		// 9) 切到「AI」：接口 + 采样参数
		findButton('AI').click();
		check(!!findInputByLabel('AI地址') && !!findInputByLabel('AI模型') && !!findInputByLabel('AIKey'),
			'AI 页显示地址 / 模型 / 密钥');
		const keyInput = findInputByLabel('AIKey');
		check(keyInput && keyInput.type === 'password', '密钥框是密码类型');
		check(!!findText('密钥已设置（不回显）；填写新值可覆盖'), 'AI 页显示密钥已设置状态');
		check(!!findInputByLabel('温度') && !!findInputByLabel('最大token'),
			'AI 页显示温度与最大 token');
		check(!!findInputByLabel('超时ms') && !!findInputByLabel('历史轮') && !!findInputByLabel('并发'),
			'AI 页显示超时 / 历史轮数 / 并发');

		// 10) 切页全程不发请求
		check(ws.sent.length === beforeSwitch, '全程切页没有发送任何请求',
			'新增 ' + (ws.sent.length - beforeSwitch) + ' 条');

		// 11) 切回引擎页，固定区仍在
		findButton('引擎').click();
		check(!!findText('包') && !!findButton('开始'), '切回引擎页后固定区与内容都在');

		console.log(failures === 0 ? '\n全部通过' : '\n失败 ' + failures + ' 项');
		process.exit(failures === 0 ? 0 : 1);
	}, 60);
}, 150);

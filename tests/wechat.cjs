const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const ts = require(process.env.TYPESCRIPT_PATH || '/Applications/DevEco-Studio.app/Contents/tools/hvigor/hvigor/node_modules/typescript');
const sentContexts = [], factoryContexts = [];
let seq = 0, installed = true, validArgs = true, accepted = true, uptimeMs = 10, pendingSend, packingGate, failSourceRelease = false, sent = [], files = new Set(), removed = 0, released = 0, writes = 0;
class Base { checkArgs() { return validArgs; } }
class Auth extends Base {} class Share extends Base {} class Transfer extends Base {}
const wx = { BaseReq: Base, SendAuthReq: Auth, SendAuthResp: class {}, SendMessageToWXReq: Share, SendMessageToWXResp: class {}, OpenBusinessViewReq: Transfer, OpenBusinessViewResp: class {}, WXImageObject: class {}, WXWebpageObject: class {}, WXMediaMessage: class {}, Log: { setLogImpl() {} },
WXAPIFactory: { createWXAPI: (_appId, context) => (factoryContexts.push(context), ({ setPayReportEnabled() {}, handleWant: (want, handler) => { if (!want.verified) return false; handler.onResp(want.response); return true; }, isWXAppInstalled: () => installed, sendReq: async (_ctx, req) => { sentContexts.push(_ctx); sent.push(req); if (accepted === 'delay') return new Promise(resolve => { pendingSend = resolve; }); if (accepted === 'throw') throw Error('private SDK exception'); return accepted; } })) } };
Share.WXSceneTimeline = 1; Share.WXSceneSession = 0;
const sdk = {
 '@tencent/wechat_open_sdk': wx, '@kit.AbilityKit': {},
 '@kit.BasicServicesKit': { systemDateTime: { TimeType: { STARTUP: 0 }, getUptime: () => uptimeMs } },
 '@kit.CryptoArchitectureKit': { cryptoFramework: { createRandom: () => ({ generateRandomSync: n => ({ data: Buffer.alloc(n, ++seq) }) }) } },
 '@kit.ArkTS': { util: { TextEncoder: class { encodeInto(value) { return new Uint8Array(Buffer.from(value, 'utf8')); } }, generateRandomUUID: () => `tx-${++seq}`, Base64Helper: class { encodeToStringSync(x) { return Buffer.from(x).toString('base64'); } decodeSync(x) { if (x === 'bad') throw Error('bad'); return new Uint8Array(Buffer.from(x, 'base64')); } } }, url: { URL } },
 '@kit.CoreFileKit': { fileUri: { getUriFromPath: x => x }, fileIo: { OpenMode: { CREATE: 1, WRITE_ONLY: 2, TRUNC: 4 }, open: async p => { files.add(p); return { fd: p }; }, close: async () => {}, write: async (_fd, bytes) => { writes++; return Math.min(2, bytes.byteLength); }, unlink: async p => { files.delete(p); removed++; } } },
 '@kit.ImageKit': { image: { createImageSource: () => ({ getImageInfo: async () => ({ mimeType: 'image/png', size: { width: 800, height: 600 } }), createPixelMap: async () => ({ release: async () => released++ }), release: async () => { released++; if (failSourceRelease) throw Error('release failed'); } }), createImagePacker: () => ({ packing: async () => { if (packingGate) await packingGate; return new ArrayBuffer(8); }, release: async () => released++ }) } }
};
const source = fs.readFileSync(`${__dirname}/../ohos/wechat-native/src/main/ets/WechatClient.ets`, 'utf8');
const output = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 } }).outputText;
const mod = { exports: {} }; vm.runInNewContext(output, { exports: mod.exports, require: key => sdk[key], Uint8Array, ArrayBuffer, Set, console });
const { WechatClient } = mod.exports;
function response(Type, req, extra = {}) { return Object.assign(new Type(), { transaction: req.transaction, errCode: 0 }, extra); }
const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };
(async () => {
 const client = WechatClient.configure('host-app-id', { cacheDir: '/tmp' });
 assert.equal(WechatClient.configure('host-app-id', {}), client);
 assert.throws(() => WechatClient.configure('other-app-id', {}));
 const receipts = []; client.addListener(r => receipts.push(r));
 assert.equal(await client.authorize('oauth-1'), 'requested');
 const req = sent.at(-1); assert(req.state.length >= 40);
 assert.equal(await client.authorize(''), 'invalid_content');
 client.onResp(response(wx.SendAuthResp, req, { state: 'forged', code: 'secret' }));
 client.onResp(response(wx.SendAuthResp, req, { state: undefined, errCode: -2 }));
 assert.equal(receipts.length, 0);
 client.onResp(response(wx.SendAuthResp, req, { state: req.state, code: 'code' }));
 assert.equal(receipts.length, 1); assert.equal(receipts[0].authorizationCode, 'code');
 client.onResp(response(wx.SendAuthResp, req, { state: req.state, code: 'code' })); assert.equal(receipts.length, 1);
 assert.equal(await client.authorize('oauth-1'), 'invalid_content');
 assert.equal(await client.authorize('oauth-2'), 'requested'); const next = sent.at(-1);
 client.onResp(response(wx.SendAuthResp, req, { state: req.state, code: 'late' })); assert.equal(receipts.length, 1);
 client.cancel('oauth-2');
 assert.equal(await client.authorize('oauth-3'), 'requested'); const third = sent.at(-1);
 client.onResp(response(wx.SendAuthResp, next, { state: next.state, code: 'late' })); assert.equal(receipts.length, 1);
 client.onResp(response(wx.SendAuthResp, third, { state: third.state, code: '' })); assert.equal(receipts.at(-1).errorCode, -1);
 accepted = 'delay'; const slow = client.authorize('slow'); const slowReq = sent.at(-1); client.cancel('slow');
 accepted = true; assert.equal(await client.authorize('new'), 'requested'); const newReq = sent.at(-1);
 pendingSend(false); assert.equal(await slow, 'cancelled');
 client.onResp(response(wx.SendAuthResp, newReq, { state: newReq.state, code: 'new-code' })); assert.equal(receipts.at(-1).requestId, 'new');
 client.onResp(response(wx.SendAuthResp, slowReq, { state: slowReq.state, code: 'late' })); assert.equal(receipts.at(-1).requestId, 'new');
 assert.equal(await client.shareWebPage('url-invalid', 'javascript:alert(1)', '', '', 'aA==', 'session'), 'invalid_content');
 assert.equal(await client.shareWebPage('url-creds', 'https://user:pw@example.com', '', '', 'aA==', 'session'), 'invalid_content');
 const beforeOversizedUrl = sent.length;
 assert.equal(await client.shareWebPage('url-utf8-limit', 'https://example.com/' + '中'.repeat(3500), '', '', 'aA==', 'session'), 'invalid_content');
 assert.equal(sent.length, beforeOversizedUrl, '10 KiB URL limit counts UTF-8 bytes before SDK submission');
 const sendsBeforeRecipient = sent.length;
 assert.equal(await client.shareImage('recipient', 'aA==', 'session', 'trusted-recipient', 'trusted-sender'), 'unsupported');
 assert.equal(await client.shareImage('recipient-timeline', 'aA==', 'timeline', 'trusted-recipient'), 'invalid_content');
 assert.equal(sent.length, sendsBeforeRecipient);
 assert.equal(await client.shareWebPage('chinese', 'https://example.com', '中'.repeat(256), '文'.repeat(512), 'aA==', 'session'), 'requested');
 const chinese = sent.at(-1); assert.equal(Buffer.byteLength(chinese.message.title), 510); assert.equal(Buffer.byteLength(chinese.message.description), 1023);
 assert.equal(chinese.message.title, '中'.repeat(170)); client.onResp(response(wx.SendMessageToWXResp, chinese));
 assert.equal(await client.shareWebPage('ascii', 'https://example.com', 'a'.repeat(300), 'b'.repeat(600), 'aA==', 'session'), 'requested');
 const ascii = sent.at(-1); assert.equal(ascii.message.title.length, 256); assert.equal(ascii.message.description.length, 512); client.onResp(response(wx.SendMessageToWXResp, ascii));
 assert.equal(client.text('e\u0301'.repeat(300), 256, 512), 'e\u0301'.repeat(128));
 assert.equal(client.text('a😀', 2, 512), 'a');
 assert.equal(await client.shareImage('oversize', Buffer.alloc(25 * 1024 * 1024 + 1).toString('base64'), 'session'), 'invalid_content');
 assert.equal(await client.shareImage('image-invalid', 'bad', 'session'), 'invalid_content');
 assert.equal(await client.shareWebPage('25m', 'https://example.com', '', '', Buffer.alloc(25 * 1024 * 1024).toString('base64'), 'session'), 'requested');
 const largeThumb = sent.at(-1); client.onResp(response(wx.SendMessageToWXResp, largeThumb));
 assert.equal(await client.shareImage('scene-invalid', 'aA==', 'other'), 'invalid_content');
 const payloadDiagnostics = [];
 client.transferDiagnostics = event => payloadDiagnostics.push(event);
 const payloadSamples = [[undefined, 'MISSING'], ['{}', 'MISSING'], ['broken', 'PARSE_FAILED'], ['', 'PARSE_FAILED'],
   ['[]', 'PARSE_FAILED'], ['null', 'PARSE_FAILED'], ['{"result":null}', 'UNKNOWN'], ['{"result":7}', 'UNKNOWN'],
   ['{"result":""}', 'UNKNOWN'], ['{"result":"private future value"}', 'UNKNOWN'],
   ['{"result":"success"}', 'RECOGNIZED'], ['{"result":"fail"}', 'RECOGNIZED'], ['{"result":"cancel"}', 'RECOGNIZED']];
 const receiptCountBeforePayload = receipts.length;
 for (const [extMsg, expected] of payloadSamples) {
   client.onResp(Object.assign(new wx.OpenBusinessViewResp(), { transaction: 'unmatched-payload', businessType: 'requestMerchantTransfer', errCode: 0, extMsg }));
   await flush();
   const observed = payloadDiagnostics.at(-1);
   assert.equal(observed.pagePayloadState, expected); assert.equal(observed.transactionMatched, false);
   assert(!JSON.stringify(observed).includes('private')); assert(!('extMsg' in observed));
 }
 assert.equal(receipts.length, receiptCountBeforePayload, 'payload classification never creates receipt ownership');
 const diagnostics = [];
 client.transferDiagnostics = event => { diagnostics.push(event); throw Error('diagnostic observer'); };
 assert.equal(await client.openMerchantTransfer('transfer', 'merchant', 'app', ' p=+&\u4e2d '), 'requested');
 const transfer = sent.at(-1); assert.equal(transfer.businessType, 'requestMerchantTransfer');
 assert(transfer.query.endsWith('package=%20p%3D%2B%26%E4%B8%AD%20'));
 assert.equal(diagnostics.at(-1).sdkAccepted, true);
 assert.equal(client.handleWant({ verified: false }), false); await flush();
 assert.equal(diagnostics.at(-1).phase, 'callback_handled'); assert.equal(diagnostics.at(-1).callbackHandled, false);
 const beforeTransferReceipt = receipts.length;
 client.onResp(response(wx.OpenBusinessViewResp, { transaction: 'stale' }, {
  businessType: 'requestMerchantTransfer', errCode: -1, errStr: 'SDK rejected', extMsg: '{"result":"fail","private":"omit"}'
 }));
 await flush();
 assert.equal(diagnostics.at(-1).transactionMatched, false); assert.equal(diagnostics.at(-1).requestId, undefined);
 assert.equal(diagnostics.at(-1).errorCode, -1); assert.equal(diagnostics.at(-1).errorMessage, 'SDK rejected');
 assert.equal(diagnostics.at(-1).pageResult, 'fail'); assert(!('extMsg' in diagnostics.at(-1)));
 assert.equal(receipts.length, beforeTransferReceipt); assert.equal(client.canResume('transfer'), true);
 client.handleWant({ verified: true, response: response(wx.OpenBusinessViewResp, transfer, {
  businessType: 'requestMerchantTransfer', extMsg: '{"result":"success"}'
 }) });
 await flush();
 const matchedDiagnostic = diagnostics.at(-2);
 assert.equal(matchedDiagnostic.transactionMatched, true); assert.equal(matchedDiagnostic.requestId, 'transfer');
 assert.equal(diagnostics.at(-1).callbackHandled, true);
 assert.equal(receipts.at(-1).pageResult, 'success'); assert(!('paid' in receipts.at(-1)));
 validArgs = false;
 assert.equal(await client.openMerchantTransfer('invalid-sdk-args', 'merchant', 'app', 'package'), 'invalid_content');
 assert.equal(diagnostics.at(-1).failureStage, 'request_check_failed'); assert.equal(diagnostics.at(-1).sdkAccepted, undefined);
 assert.equal(diagnostics.at(-1).checkArgsPassed, false); assert.equal(diagnostics.at(-1).installed, true);
 validArgs = true; accepted = false;
 assert.equal(await client.openMerchantTransfer('rejected-transfer', 'merchant', 'app', 'package'), 'failed');
 assert.equal(diagnostics.at(-1).failureStage, 'send_rejected'); assert.equal(diagnostics.at(-1).sdkAccepted, false);
 accepted = 'throw';
 assert.equal(await client.openMerchantTransfer('throwing-transfer', 'merchant', 'app', 'package'), 'failed');
 assert.equal(diagnostics.at(-1).failureStage, 'sdk_exception'); assert.equal(diagnostics.at(-1).errorMessage, undefined);
 accepted = true; installed = false;
 assert.equal(await client.openMerchantTransfer('missing-wechat-transfer', 'merchant', 'app', 'package'), 'not_installed');
 assert.equal(diagnostics.at(-1).phase, 'preflight'); assert.equal(diagnostics.at(-1).failureStage, 'not_installed');
 assert.equal(diagnostics.at(-1).installed, false);
 installed = true; client.transferDiagnostics = null;
 assert.equal(await client.shareImage('image', 'aGVsbG8=', 'timeline'), 'requested');
 assert.equal(files.size, 1); assert.equal(writes, 3);
 const img = sent.at(-1); assert.equal(img.scene, 1);
 assert.equal(client.canResume('image'), false);
 assert.equal(client.cancel('image'), false); assert.equal(files.size, 1, 'accepted image URI must remain readable');
 assert.equal(await client.shareImage('image-repeat', 'aGVsbG8=', 'session'), 'requested');
 const repeatImg = sent.at(-1); assert.equal(files.size, 2);
 const beforeImageReceipts = receipts.length;
 assert.equal(await client.shareWebPage('after-image-web', 'https://example.com', '', '', 'aA==', 'session'), 'requested');
 const afterImageWeb = sent.at(-1);
 client.onResp(response(wx.SendAuthResp, img, { state: 'wrong-kind', code: 'code' })); assert.equal(files.size, 2);
 client.onResp(response(wx.SendMessageToWXResp, img)); await flush(); assert.equal(files.size, 1);
 assert.equal(receipts.length, beforeImageReceipts); assert.equal(client.canResume('after-image-web'), true);
 assert.equal(client.cancel('image'), false); assert.equal(files.size, 1, 'old image cancel cannot delete the newer image');
 client.onResp(response(wx.SendMessageToWXResp, img)); assert.equal(client.canResume('after-image-web'), true);
 client.onResp(response(wx.SendMessageToWXResp, afterImageWeb)); assert.equal(receipts.at(-1).requestId, 'after-image-web');
 assert.equal(await client.openMerchantTransfer('after-image-transfer', 'merchant', 'app', 'package'), 'requested');
 const afterImageTransfer = sent.at(-1);
 client.onResp(response(wx.SendMessageToWXResp, repeatImg)); await flush(); assert.equal(files.size, 0);
 assert.equal(client.canResume('after-image-transfer'), true);
 client.onResp(response(wx.OpenBusinessViewResp, afterImageTransfer, { businessType: 'requestMerchantTransfer' }));
 const before = removed; accepted = false;
 assert.equal(await client.shareImage('image-rejected', 'aGVsbG8=', 'session'), 'failed'); await flush(); assert(removed > before); assert.equal(files.size, 0);
 accepted = true; let finish; packingGate = new Promise(r => finish = r);
 const cancelPreparing = client.shareImage('image-cancel', 'aGVsbG8=', 'session'); await flush(); client.cancel('image-cancel'); finish(); assert.equal(await cancelPreparing, 'cancelled'); packingGate = null; assert.equal(files.size, 0);
 installed = false; assert.equal(await client.authorize('no-wechat'), 'not_installed');
 assert(released >= 9);
 // 请求进程 -> 丢失所有组件内存 -> 回跳先到 -> 可信日志恢复 -> 后挂 Kuikly 监听。
 const fresh = () => { const mod = { exports: {} }; vm.runInNewContext(output, { exports: mod.exports, require: key => sdk[key], Uint8Array, ArrayBuffer, Set, Map }); return mod.exports.WechatClient; };
 // 图片不进入可信业务日志，SDK受理后可立即开始下一笔；文件生命周期独立于业务等待。
 installed = true;
 const ImageOnly = fresh(); let imageJournalWrites = 0;
 const imageOnly = ImageOnly.configure('host-app-id', { cacheDir: '/tmp' }, { load: () => null, save: () => { imageJournalWrites++; throw Error('image must not touch journal'); } });
 assert.equal(await imageOnly.shareImage('image-no-journal', 'aGVsbG8=', 'session'), 'requested'); const noJournalReq = sent.at(-1);
 assert.equal(imageJournalWrites, 0); assert.equal(imageOnly.canResume('image-no-journal'), false);
 imageOnly.onResp(response(wx.SendMessageToWXResp, noJournalReq)); await flush(); assert.equal(files.size, 0);
 const ImageFlow = fresh(); let imageSaved = null; const imageResults = [];
 const imageFlow = ImageFlow.configure('host-app-id', { cacheDir: '/tmp' }, { load: () => imageSaved, save: value => { imageSaved = value; } });
 imageFlow.addListener(value => imageResults.push(value));
 accepted = 'delay'; const delayedImage = imageFlow.shareImage('image-delayed', 'aGVsbG8=', 'session'); await new Promise(resolve => setImmediate(resolve));
 const delayedImageReq = sent.at(-1); const delayedImageAck = pendingSend;
 assert.equal(imageSaved, null); assert.equal(files.size, 1);
 assert.equal(await imageFlow.shareImage('image-submitting-invalid', 'aGVsbG8=', 'other'), 'invalid_content');
 assert.equal(imageFlow.cancel('image-delayed'), true); await flush(); assert.equal(files.size, 1, 'in-flight SDK can still read the URI');
 accepted = true; assert.equal(await imageFlow.authorize('image-successor-auth'), 'requested'); const successorAuth = sent.at(-1);
 delayedImageAck(true); assert.equal(await delayedImage, 'cancelled'); assert.equal(files.size, 1);
 assert.equal(imageSaved.requestId, 'image-successor-auth'); assert.equal(imageFlow.canResume('image-successor-auth'), true);
 imageFlow.onResp(response(wx.SendMessageToWXResp, delayedImageReq)); await flush(); assert.equal(files.size, 0);
 assert.equal(imageSaved.requestId, 'image-successor-auth'); assert.equal(imageResults.length, 0);
 imageFlow.onResp(response(wx.SendAuthResp, successorAuth, { state: successorAuth.state, code: 'successor-code' })); assert.equal(imageResults.at(-1).requestId, 'image-successor-auth');
 // SDK回执可能早于send Promise；回执只清图片，受理返回前仍互斥。
 accepted = 'delay'; const earlyImage = imageFlow.shareImage('image-early-receipt', 'aGVsbG8=', 'session'); await new Promise(resolve => setImmediate(resolve));
 const earlyImageReq = sent.at(-1); const earlyImageAck = pendingSend;
 imageFlow.onResp(response(wx.SendMessageToWXResp, earlyImageReq)); await flush(); assert.equal(files.size, 0);
 accepted = true; assert.equal(await imageFlow.authorize('image-before-ack-auth'), 'requested'); imageFlow.cancel('image-before-ack-auth');
 earlyImageAck(true); assert.equal(await earlyImage, 'requested'); assert.equal(imageFlow.canResume('image-early-receipt'), false);
 assert.equal(imageResults.length, 1); accepted = true;
 accepted = 'delay'; const refusedAfterCancel = imageFlow.shareImage('image-cancelled-rejected', 'aGVsbG8=', 'session'); await new Promise(resolve => setImmediate(resolve));
 const refusedImageAck = pendingSend; assert.equal(imageFlow.cancel('image-cancelled-rejected'), true);
 accepted = true; assert.equal(await imageFlow.shareImage('image-newer-file', 'aGVsbG8=', 'session'), 'requested'); const newerImageReq = sent.at(-1);
 assert.equal(files.size, 2); refusedImageAck(false); assert.equal(await refusedAfterCancel, 'cancelled'); await flush();
 assert.equal(files.size, 1); assert(files.has(newerImageReq.message.mediaObject.uri), 'old rejection cannot remove the newer file');
 imageFlow.onResp(response(wx.SendMessageToWXResp, newerImageReq)); await flush(); assert.equal(files.size, 0);
 let saved = null;
 const store = { load: () => saved, save: request => { saved = request ? { ...request } : null; } };
 installed = true;
 const First = fresh(); const first = First.configure('host-app-id', { cacheDir: '/tmp' }, store);
 assert.equal(await first.authorize('cold-oauth'), 'requested'); const coldReq = sent.at(-1);
 assert.equal(saved.transaction, coldReq.transaction); assert.equal(saved.state, coldReq.state);
 const Second = fresh();
 const valid = response(wx.SendAuthResp, coldReq, { state: coldReq.state, code: 'cold-code' });
 assert.equal(Second.forwardWant({ verified: true, response: valid }), false);
 const second = Second.configure('host-app-id', { cacheDir: '/tmp' }, store);
 assert.equal(saved, null);
 const moduleSource = fs.readFileSync(`${__dirname}/../ohos/wechat-native/src/main/ets/WechatModule.ets`, 'utf8');
 const moduleOutput = ts.transpileModule(moduleSource, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 } }).outputText;
 const render = { KuiklyRenderBaseModule: class { onDestroy() { this.baseDestroyed = true; } } };
 const moduleExports = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: moduleExports.exports, require: key => key === './WechatClient' ? { WechatClient: Second } : render, Set });
 const unrelated = new moduleExports.exports.WechatModule(); const wrongPage = [];
 unrelated.call('listen', '{}', result => wrongPage.push(result)); assert.equal(wrongPage.length, 0);
 const page = new moduleExports.exports.WechatModule(); const coldReceipts = [];
 page.call('listen', JSON.stringify({ restoredRequestId: 'cold-oauth' }), result => coldReceipts.push(result));
 assert.equal(coldReceipts.length, 1); assert.equal(coldReceipts[0].requestId, 'cold-oauth');
 second.handleWant({ verified: true, response: valid }); assert.equal(coldReceipts.length, 1);
 page.onDestroy();
 const again = new moduleExports.exports.WechatModule();
 again.call('listen', JSON.stringify({ restoredRequestId: 'cold-oauth' }), result => coldReceipts.push(result));
 assert.equal(coldReceipts.length, 1);
 const Third = fresh(); const thirdClient = Third.configure('host-app-id', { cacheDir: '/tmp' }, store); const repeats = [];
 thirdClient.addListener(r => repeats.push(r)); thirdClient.handleWant({ verified: true, response: valid }); assert.equal(repeats.length, 0);
 assert.equal(await thirdClient.authorize('type-guard'), 'requested'); const typeReq = sent.at(-1);
 thirdClient.handleWant({ verified: false, response: response(wx.SendAuthResp, typeReq, { state: typeReq.state, code: 'forged' }) });
 thirdClient.handleWant({ verified: true, response: response(wx.SendMessageToWXResp, typeReq) });
 thirdClient.handleWant({ verified: true, response: response(wx.SendAuthResp, { transaction: 'unknown' }, { state: typeReq.state, code: 'code' }) });
 thirdClient.handleWant({ verified: true, response: response(wx.SendAuthResp, typeReq, { state: 'wrong', code: 'code' }) });
 assert.equal(repeats.length, 0); assert.equal(await thirdClient.authorize('type-guard'), 'invalid_content');
 thirdClient.cancel('type-guard'); assert.equal(saved, null);
 const Fourth = fresh(); const fourth = Fourth.configure('host-app-id', { cacheDir: '/tmp' }, store); const cancelled = [];
 fourth.addListener(r => cancelled.push(r)); fourth.handleWant({ verified: true, response: response(wx.SendAuthResp, typeReq, { state: typeReq.state, code: 'late' }) }); assert.equal(cancelled.length, 0);
 assert.equal(await fourth.openMerchantTransfer('cold-transfer', 'merchant', 'app', 'package'), 'requested'); const coldTransfer = sent.at(-1);
 assert.equal(saved, null, '已受理转账不再持久占用发送槽');
 fourth.handleWant({ verified: true, response: response(wx.OpenBusinessViewResp, coldTransfer, { businessType: 'wrong', extMsg: '{"result":"success"}' }) }); assert.equal(cancelled.length, 0);
 fourth.handleWant({ verified: true, response: response(wx.OpenBusinessViewResp, coldTransfer, { businessType: 'requestMerchantTransfer', extMsg: '{"result":"success"}' }) });
 assert.equal(cancelled.length, 1); assert.equal(cancelled[0].requestId, 'cold-transfer'); assert.equal(cancelled[0].pageResult, 'success'); assert(!('paid' in cancelled[0]));
 const Fifth = fresh(); const coldDiagnostics = [];
 Fifth.forwardWant({ verified: true, response: response(wx.OpenBusinessViewResp, coldTransfer, { businessType: 'requestMerchantTransfer', extMsg: '{"result":"success"}' }) });
 const fifth = Fifth.configure('host-app-id', { cacheDir: '/tmp' }, store, event => coldDiagnostics.push(event));
 assert.equal(Fifth.configure('host-app-id', {}, undefined), fifth); await flush();
 assert.equal(coldDiagnostics.length, 1); assert.equal(coldDiagnostics[0].transactionMatched, false);
 const transferReceipts = []; const transferListener = r => transferReceipts.push(r); fifth.addListener(transferListener);
 assert.equal(transferReceipts.length, 0, '跨进程旧转账回执不能创建新的可信归属'); fifth.removeListener(transferListener);
 assert.equal(await fifth.authorize('buffer-cancel'), 'requested'); const bufferedReq = sent.at(-1);
 fifth.handleWant({ verified: true, response: response(wx.SendAuthResp, bufferedReq, { state: bufferedReq.state, code: 'code' }) });
 fifth.cancel('buffer-cancel'); const cancelledBuffer = []; fifth.addListener(r => cancelledBuffer.push(r)); assert.equal(cancelledBuffer.length, 0);
 // 页面销毁取消可信 pending；下一进程没有可恢复记录。
 assert.equal(await second.authorize('disposed-page'), 'requested'); const disposedReq = sent.at(-1);
 const ownedPage = new moduleExports.exports.WechatModule(); ownedPage.call('listen', JSON.stringify({ restoredRequestId: 'disposed-page' }), () => assert.fail('disposed page receipt'));
 ownedPage.onDestroy(); assert.equal(saved, null); second.handleWant({ verified: true, response: response(wx.SendAuthResp, disposedReq, { state: disposedReq.state, code: 'late' }) });
 // 实际 ArkTS Module -> Client 取消桥：失败不释放 owner，不宣告 CANCELLED。
 const CancelClient = fresh(); let cancelSaved = null, failClear = false;
 const cancelClient = CancelClient.configure('host-app-id', { cacheDir: '/tmp' }, {
  load: () => cancelSaved,
  save: value => { if (failClear) throw Error('disk unavailable'); cancelSaved = value ? { ...value } : null; }
 });
 const cancelModule = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: cancelModule.exports, require: key => key === './WechatClient' ? { WechatClient: CancelClient } : render, Set });
 const cancelPage = new cancelModule.exports.WechatModule(); const cancelReceipts = [], cancelAcks = [], submissions = [];
 cancelPage.call('listen', '{}', value => cancelReceipts.push(value));
 const callCancel = id => cancelPage.call('cancel', JSON.stringify({ requestId: id }), value => cancelAcks.push(value.status));
 cancelPage.call('authorize', JSON.stringify({ requestId: 'cancel-fails-late-receipt' }), value => submissions.push(value.status)); await flush();
 const cancelReq = sent.at(-1); assert.equal(submissions.at(-1), 'requested');
 failClear = true; callCancel('cancel-fails-late-receipt'); assert.equal(cancelAcks.at(-1), 'failed');
 assert.equal(cancelSaved.requestId, 'cancel-fails-late-receipt'); assert.equal(cancelClient.canResume('cancel-fails-late-receipt'), false, 'active owner cannot be restored by another page');
 callCancel('unknown'); assert.equal(cancelAcks.at(-1), 'no_pending');
 const foreignPage = new cancelModule.exports.WechatModule(); foreignPage.call('listen', '{}', () => assert.fail('foreign receipt'));
 foreignPage.call('cancel', JSON.stringify({ requestId: 'cancel-fails-late-receipt' }), value => assert.equal(value.status, 'no_pending'));
 await assert.rejects(cancelClient.authorize('blocked-replacement'), /disk unavailable/);
 failClear = false;
 cancelClient.handleWant({ verified: true, response: response(wx.SendAuthResp, cancelReq, { state: cancelReq.state, code: 'late-but-owned' }) });
 assert.equal(cancelReceipts.length, 1); assert.equal(cancelReceipts[0].requestId, 'cancel-fails-late-receipt');
 callCancel('cancel-fails-late-receipt'); assert.equal(cancelAcks.at(-1), 'no_pending');
 cancelPage.call('authorize', JSON.stringify({ requestId: 'cancel-retry' }), value => submissions.push(value.status)); await flush();
 const retryReq = sent.at(-1); failClear = true; callCancel('cancel-retry'); assert.equal(cancelAcks.at(-1), 'failed');
 failClear = false; callCancel('cancel-retry'); assert.equal(cancelAcks.at(-1), 'cancelled'); assert.equal(cancelSaved, null);
 callCancel('cancel-retry'); assert.equal(cancelAcks.at(-1), 'no_pending');
 cancelClient.handleWant({ verified: true, response: response(wx.SendAuthResp, retryReq, { state: retryReq.state, code: 'cancelled-late' }) });
 assert.equal(cancelReceipts.length, 1);
 // 发送尚未返回时成功取消，旧 perform 不得再产生第二个 CANCELLED 或 REQUESTED。
 accepted = 'delay'; const beforeSubmit = submissions.length;
 cancelPage.call('authorize', JSON.stringify({ requestId: 'cancel-before-submit-ack' }), value => submissions.push(value.status));
 await flush(); callCancel('cancel-before-submit-ack'); assert.equal(cancelAcks.at(-1), 'cancelled');
 pendingSend(true); await flush(); assert.equal(submissions.length, beforeSubmit); accepted = true;
 failSourceRelease = true;
 cancelPage.call('image', JSON.stringify({ requestId: 'accepted-release-failure', data: 'aGVsbG8=', scene: 'session' }), value => submissions.push(value.status));
 await new Promise(resolve => setImmediate(resolve)); failSourceRelease = false;
 const releaseReq = sent.at(-1); assert.equal(submissions.at(-1), 'requested');
 assert.equal(cancelSaved, null); assert.equal(cancelClient.canResume('accepted-release-failure'), false);
 callCancel('accepted-release-failure'); assert.equal(cancelAcks.at(-1), 'no_pending');
 cancelClient.handleWant({ verified: true, response: response(wx.SendMessageToWXResp, releaseReq) });
 await flush(); assert.equal(cancelReceipts.length, 1); assert.equal(cancelSaved, null); assert.equal(files.size, 0);
 cancelPage.call('authorize', JSON.stringify({ requestId: 'destroy-clear-failure' }), value => submissions.push(value.status)); await flush();
 const destroyReq = sent.at(-1); failClear = true;
 assert.throws(() => cancelPage.onDestroy(), /disk unavailable/);
 assert.equal(cancelPage.baseDestroyed, true);
 assert.equal(cancelClient.canResume('destroy-clear-failure'), true);
 assert.equal(cancelSaved.requestId, 'destroy-clear-failure');
 failClear = false;
 const restoredPage = new cancelModule.exports.WechatModule(); const restoredReceipts = [];
 restoredPage.call('listen', JSON.stringify({ restoredRequestId: 'destroy-clear-failure' }), value => restoredReceipts.push(value));
 cancelClient.handleWant({ verified: true, response: response(wx.SendAuthResp, destroyReq, { state: destroyReq.state, code: 'restored' }) });
 assert.equal(restoredReceipts.length, 1); assert.equal(restoredReceipts[0].requestId, 'destroy-clear-failure');
 assert.equal(cancelReceipts.length, 1, 'destroyed owner cannot receive the restored receipt');
 restoredPage.onDestroy(); foreignPage.onDestroy();
 console.log('Real OHOS cancel bridge: failed clear retains owner, late receipt, unknown/foreign/completed ID, retry and late submission ack passed');

 // 移除独立 CMP UI 后的回归复核：受理与回执分离、活动页面归属、释放异常不改写SDK受理结果。
 const RegressionClient = fresh(); let regressionSaved = null, duringClear;
 const regressionClient = RegressionClient.configure('host-app-id', { cacheDir: '/tmp' }, {
   load: () => regressionSaved,
   save: value => { if (!value) duringClear?.(); regressionSaved = value ? { ...value } : null; }
 });
 const regressionModule = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: regressionModule.exports, require: key => key === './WechatClient' ? { WechatClient: RegressionClient } : render, Set });
 const makePage = () => new regressionModule.exports.WechatModule();
 const owner = makePage(), ownerReceipts = [];
 owner.call('listen', '{}', value => ownerReceipts.push(value));
 const scenarios = [
   ['authorize', {}, wx.SendAuthResp, req => ({ state: req.state, code: 'fixture-code' })],
   ['webpage', { url: 'https://example.com', title: '', description: '', thumbnail: 'aA==', scene: 'session' }, wx.SendMessageToWXResp, () => ({})],
   ['transfer', { merchantId: 'merchant', appId: 'app', packageValue: 'package' }, wx.OpenBusinessViewResp, () => ({ businessType: 'requestMerchantTransfer' })]
 ];
 for (const [method, args, Type, extra] of scenarios) {
   accepted = 'delay'; const id = 'early-receipt-' + method, submitted = [];
   owner.call(method, JSON.stringify({ ...args, requestId: id }), value => submitted.push(value.status));
   await new Promise(resolve => setImmediate(resolve));
   const req = sent.at(-1), ack = pendingSend, before = ownerReceipts.length;
   regressionClient.onResp(response(Type, req, extra(req)));
   assert.equal(ownerReceipts.length, before + 1); assert.deepEqual(submitted, []);
   owner.call(method, JSON.stringify({ ...args, requestId: id }), value => assert.equal(value.status, 'busy'));
   ack(true); await flush(); assert.deepEqual(submitted, ['requested'], method + ' must keep submit ack after early receipt');
   regressionClient.onResp(response(Type, req, extra(req))); assert.equal(ownerReceipts.length, before + 1);
 }
 accepted = true;
 owner.call('authorize', JSON.stringify({ requestId: 'active-owner' }), () => {}); await flush();
 const activeReq = sent.at(-1), intruder = makePage(), intruderReceipts = [];
 intruder.call('listen', JSON.stringify({ restoredRequestId: 'active-owner' }), value => intruderReceipts.push(value));
 intruder.call('cancel', JSON.stringify({ requestId: 'active-owner' }), value => assert.equal(value.status, 'no_pending'));
 assert.equal(regressionSaved.requestId, 'active-owner');
 const beforeActive = ownerReceipts.length;
 regressionClient.onResp(response(wx.SendAuthResp, activeReq, { state: activeReq.state, code: 'owned' }));
 assert.equal(ownerReceipts.length, beforeActive + 1); assert.deepEqual(intruderReceipts, []);
 owner.call('authorize', JSON.stringify({ requestId: 'release-reservation' }), () => {}); await flush();
 duringClear = () => assert.equal(regressionClient.canResume('release-reservation'), false, 'release must reserve owner through journal cleanup');
 owner.onDestroy(); duringClear = undefined; assert.equal(regressionSaved, null); intruder.onDestroy();
 failSourceRelease = true;
 assert.equal(await regressionClient.shareWebPage('raw-web-release-failure', 'https://example.com', '', '', 'aA==', 'session'), 'requested');
 const rawReleaseReq = sent.at(-1);
 regressionClient.onResp(response(wx.SendMessageToWXResp, rawReleaseReq));
 const releasePage = makePage(), releaseReceipts = [], releaseStatuses = [];
 releasePage.call('listen', '{}', value => releaseReceipts.push(value));
 releasePage.call('webpage', JSON.stringify({ requestId: 'module-web-release-failure', url: 'https://example.com', title: '', description: '', thumbnail: 'aA==', scene: 'session' }), value => releaseStatuses.push(value.status));
 await new Promise(resolve => setImmediate(resolve)); failSourceRelease = false;
 assert.deepEqual(releaseStatuses, ['requested']);
 const moduleReleaseReq = sent.at(-1);
 regressionClient.onResp(response(wx.SendMessageToWXResp, moduleReleaseReq)); assert.equal(releaseReceipts.length, 1);
 assert.equal(regressionSaved, null); releasePage.onDestroy();
 for (const ticks of [3, 4, 5]) {
   const abaPage = makePage(), id = 'cancel-reentry-' + ticks, oldStatuses = [], newStatuses = [];
   abaPage.call('listen', '{}', () => {});
   accepted = 'delay';
   abaPage.call('authorize', JSON.stringify({ requestId: id }), value => oldStatuses.push(value.status));
   await flush(); const ack = pendingSend;
   ack(true);
   for (let tick = 0; tick < ticks; tick++) await Promise.resolve();
   abaPage.call('cancel', JSON.stringify({ requestId: id }), value => assert.equal(value.status, 'cancelled'));
   abaPage.call('authorize', JSON.stringify({ requestId: id }), value => newStatuses.push(value.status));
   await flush();
   assert.deepEqual(oldStatuses, [], 'cancelled submit must stay silent after ' + ticks + ' microtasks');
   assert.deepEqual(newStatuses, ['invalid_content'], 'reused ID must receive its own rejection after ' + ticks + ' microtasks');
   abaPage.onDestroy(); accepted = true;
 }
 console.log('Expanded SDK regressions: 10 scenarios passed (3 early receipts, active owner, release reservation, raw/module webpage cleanup failure, 3 cancel/reentry timings)');

 // 诊断在回执清除 ID 前绑定原监听。并行页面仅接收属于自己的诊断。
 const firstDiagnosticPage = makePage(), secondDiagnosticPage = makePage(), legacyPage = makePage();
 const firstEvents = [], secondEvents = [], legacyEvents = [];
 const diagnosticOptions = '{"transferDiagnostics":true}';
 const transferArgs = (requestId) => JSON.stringify({ requestId, merchantId: 'merchant', appId: 'app', packageValue: 'private package' });
 firstDiagnosticPage.call('listen', diagnosticOptions, value => firstEvents.push(value));
 secondDiagnosticPage.call('listen', diagnosticOptions, value => secondEvents.push(value));
 legacyPage.call('listen', '{}', value => legacyEvents.push(value));
 accepted = 'delay';
 firstDiagnosticPage.call('transfer', transferArgs('owned-diagnostics'), value => assert.equal(value.status, 'requested'));
 await flush(); const diagnosticReq = sent.at(-1), diagnosticAck = pendingSend;
 const diagnosticResponse = (transaction) => response(wx.OpenBusinessViewResp, { transaction }, {
   businessType: 'requestMerchantTransfer', errCode: -2, errStr: 'SDK raw private detail', extMsg: '{"result":"cancel","extra":"private payload"}'
 });
 regressionClient.onResp(diagnosticResponse('foreign')); await flush();
 assert.deepEqual(firstEvents, []); assert.deepEqual(secondEvents, []); assert.deepEqual(legacyEvents, []);
 regressionClient.onResp(diagnosticResponse(diagnosticReq.transaction));
 assert.equal(firstEvents[0].requestId, 'owned-diagnostics'); assert.equal(firstEvents[0].event, undefined);
 uptimeMs += 46; diagnosticAck(true); await flush();
 const matchedEvent = firstEvents[1], elapsedEvent = firstEvents[2];
 assert.equal(matchedEvent.event, 'transfer_diagnostic'); assert.equal(matchedEvent.platform, 'ohos');
 assert.equal(matchedEvent.stage, 'callback'); assert.equal(matchedEvent.transactionMatched, true);
 assert.equal(matchedEvent.errorCode, -2); assert.equal(matchedEvent.pageResult, 'cancel');
 assert.equal(matchedEvent.pagePayloadState, 'RECOGNIZED');
 assert.equal(matchedEvent.requestId, 'owned-diagnostics'); assert(!JSON.stringify(matchedEvent).includes('private'));
 assert.equal(elapsedEvent.stage, 'submission'); assert.equal(elapsedEvent.requestId, 'owned-diagnostics');
 assert.equal(elapsedEvent.elapsedMs, 46); assert.equal(elapsedEvent.sdkAccepted, true);
 assert.equal(elapsedEvent.checkArgsPassed, true); assert.equal(elapsedEvent.installed, true);
 assert.deepEqual(secondEvents, []); assert.deepEqual(legacyEvents, []);
 secondDiagnosticPage.onDestroy();
 regressionClient.onResp(diagnosticResponse('unmatched')); await flush();
 assert.equal(firstEvents.at(-1).transactionMatched, false); assert.equal(firstEvents.at(-1).requestId, undefined);
 assert.deepEqual(legacyEvents, []);
 firstDiagnosticPage.call('transfer', transferArgs('diagnostic-listener-replaced'), value => assert.equal(value.status, 'requested'));
 await flush(); const replacedAck = pendingSend, replacedReq = sent.at(-1);
 const replacementDiagnosticEvents = [], oldEventCount = firstEvents.length;
 firstDiagnosticPage.call('listen', diagnosticOptions, value => replacementDiagnosticEvents.push(value));
 replacedAck(true); await flush();
 assert.equal(firstEvents.length, oldEventCount); assert.deepEqual(replacementDiagnosticEvents, []);
 regressionClient.onResp(diagnosticResponse(replacedReq.transaction)); await flush();
 assert.equal(replacementDiagnosticEvents[0].requestId, 'diagnostic-listener-replaced');
 assert.equal(replacementDiagnosticEvents[1].event, 'transfer_diagnostic');
 firstDiagnosticPage.onDestroy(); legacyPage.onDestroy(); accepted = true;
 console.log('OHOS transfer diagnostics: opted-in ownership, re-registration, unmatched receipts, elapsed SDK wait, and safe projection passed');

 // 回放中撤销/替换注册必须保留未消费项，包括同一函数的重注册和ID过滤。
 for (const mode of ['remove', 'replace', 'same-listener']) {
   const Replay = fresh(); const replay = Replay.configure('host-app-id', { cacheDir: '/tmp' });
   for (let i = 0; i < 3; i++) {
     const id = 'replay-' + mode + '-' + i;
     assert.equal(await replay.authorize(id), 'requested'); const req = sent.at(-1);
     replay.onResp(response(wx.SendAuthResp, req, { state: req.state, code: 'fixture-code' }));
   }
   const old = [], next = []; let registration = 0;
   const successor = r => next.push(r.requestId);
   const listener = r => {
     (mode === 'same-listener' && registration ? next : old).push(r.requestId);
     if (!registration) {
       registration++;
       replay.removeListener(listener);
       if (mode === 'replace') replay.addListener(successor);
       if (mode === 'same-listener') replay.addListener(listener);
     }
   };
   replay.addListener(listener, new Set(['replay-' + mode + '-0', 'replay-' + mode + '-1']));
   assert.deepEqual(old, ['replay-' + mode + '-0']);
   if (mode === 'remove') replay.addListener(successor);
   assert.deepEqual(next, ['replay-' + mode + '-1', 'replay-' + mode + '-2']);
   const duplicate = []; replay.addListener(r => duplicate.push(r)); assert.equal(duplicate.length, 0);
 }
 // Map不能在当前回执投递中再次访问回调刚创建的新注册。
 const Live = fresh(); const live = Live.configure('host-app-id', { cacheDir: '/tmp' });
 let liveCalls = 0;
 const liveListener = () => {
   liveCalls++; live.removeListener(liveListener); live.addListener(liveListener);
   assert.equal(liveCalls, 1, 're-registration must not consume the same live receipt twice');
 };
 live.addListener(liveListener); await live.authorize('live-owner-reentry');
 const liveReq = sent.at(-1);
 live.onResp(response(wx.SendAuthResp, liveReq, { state: liveReq.state, code: 'fixture-code' }));
 assert.equal(liveCalls, 1);
 const Limits = fresh(); const limits = Limits.configure('host-app-id', { cacheDir: '/tmp' });
 assert.equal(await limits.authorize('😀'.repeat(65)), 'invalid_content');
 assert.equal(await limits.authorize('e\u0301'.repeat(65)), 'invalid_content');
 assert.equal(await limits.authorize('😀'.repeat(64)), 'requested');
 assert.equal(limits.cancel('😀'.repeat(64)), true);
 for (const saved of [
   { requestId: '😀'.repeat(65), transaction: 'fixture-tx', kind: 'authorization', state: 'state' },
   { requestId: 'id', transaction: 'fixture-tx', kind: 'authorization', state: '😀'.repeat(129) },
 ]) {
   const Restored = fresh(); const restored = Restored.configure('host-app-id', { cacheDir: '/tmp' }, { load: () => saved, save() {} });
   assert.equal(restored.canResume(saved.requestId), false);
   assert.equal(await restored.authorize('fresh-after-invalid-journal'), 'requested');
   assert.equal(restored.cancel('fresh-after-invalid-journal'), true);
 }
 const Boundary = fresh(); const boundarySaved = { requestId: '😀'.repeat(64), transaction: 'fixture-tx', kind: 'authorization', state: '😀'.repeat(128) };
 const boundary = Boundary.configure('host-app-id', { cacheDir: '/tmp' }, { load: () => boundarySaved, save() {} });
 assert.equal(boundary.canResume(boundarySaved.requestId), true);
 console.log('OHOS replay revoke/replace/re-register retains remaining filtered receipts once; UTF16 ID boundaries passed');
 console.log('OHOS cold process, SDK verification, trusted journal, late Kuikly listener, cancellation and replay checks passed');
 const Context = fresh();
 const mainContext = { cacheDir: '/cache-main' }, liveContext = { cacheDir: '/cache-live' };
 const beforeFactories = factoryContexts.length;
 const scoped = Context.configure('host-app-id', mainContext);
 assert.equal(Context.configure('host-app-id', liveContext), scoped);
 assert.equal(factoryContexts.length, beforeFactories + 1, '多 Ability 共用唯一 SDK');
 assert.equal(await scoped.openMerchantTransfer('context-transfer', 'merchant', 'app', 'package'), 'requested');
 assert.equal(sentContexts.at(-1), liveContext, '直播领取必须使用本次配置的 Audience context');
 scoped.cancel('context-transfer');
 let finishPacking;
 packingGate = new Promise(resolve => { finishPacking = resolve; });
 const inFlightImage = scoped.shareImage('context-image', 'aGVsbG8=', 'session');
 await flush();
 Context.configure('host-app-id', mainContext);
 finishPacking(); packingGate = null;
 assert.equal(await inFlightImage, 'requested');
 assert.equal(sentContexts.at(-1), liveContext, '图片异步准备期间切换 owner 不改变已开始请求');
 const contextImage = sent.at(-1);
 assert(contextImage.message.mediaObject.uri.startsWith('/cache-live/'));
 scoped.onResp(response(wx.SendMessageToWXResp, contextImage)); await flush();
 assert.equal(await scoped.authorize('context-next-auth'), 'requested');
 assert.equal(sentContexts.at(-1), mainContext, '后继请求使用最新调用方 context');
 scoped.cancel('context-next-auth');
 // 三类并行，替换立即终止本地等待；迟 SDK ack / 回执不能清掉任何后继轮。
 const Parallel = fresh(); let parallelJournal = null, rejectJournal = false;
 const parallel = Parallel.configure('parallel-app', mainContext, {
   load: () => parallelJournal,
   save: value => { if (rejectJournal) throw Error('atomic journal rejected'); parallelJournal = value ? { ...value } : null; }
 });
 const parallelReceipts = [], controls = [];
 parallel.addListener(r => parallelReceipts.push(r), null, (id, status) => controls.push({ id, status }));
 accepted = 'delay'; let oldAuthStatus;
 const oldAuthorization = parallel.authorize('parallel-auth-old').then(value => oldAuthStatus = value);
 const oldAuthReq = sent.at(-1), oldAuthAck = pendingSend;
 const oldWeb = parallel.shareWebPage('parallel-web-old', 'https://example.com', '', '', 'aA==', 'session');
 await new Promise(resolve => setImmediate(resolve)); const oldWebReq = sent.at(-1), oldWebAck = pendingSend;
 const oldTransfer = parallel.openMerchantTransfer('parallel-transfer-old', 'merchant', 'app', 'package');
 const oldTransferReq = sent.at(-1), oldTransferAck = pendingSend;
 assert.equal(parallel.currentRequests.size, 3); assert.equal(parallelJournal.requestId, 'parallel-auth-old');
 accepted = true; assert.equal(await parallel.authorize('parallel-auth-new'), 'requested'); const newAuthReq = sent.at(-1);
 await flush(); assert.equal(oldAuthStatus, 'cancelled', 'replacement cannot wait for the SDK ack');
 assert.equal(parallelJournal.requestId, 'parallel-auth-new'); assert.equal(controls[0].id, 'parallel-auth-old');
 oldAuthAck(false); await oldAuthorization; assert.equal(parallelJournal.requestId, 'parallel-auth-new');
 parallel.onResp(response(wx.SendAuthResp, oldAuthReq, { state: oldAuthReq.state, code: 'late' }));
 assert.equal(parallelReceipts.length, 0); assert.equal(parallel.cancel('parallel-auth-old'), false);
 assert.equal(await parallel.shareWebPage('parallel-web-new', 'https://example.com', '', '', 'aA==', 'session'), 'requested');
 const newWebReq = sent.at(-1); assert.equal(await oldWeb, 'cancelled');
 assert.equal(await parallel.openMerchantTransfer('parallel-transfer-new', 'merchant', 'app', 'package'), 'requested');
 const newTransferReq = sent.at(-1); assert.equal(await oldTransfer, 'cancelled');
 oldWebAck(true); oldTransferAck(false); await flush();
 parallel.onResp(response(wx.SendMessageToWXResp, oldWebReq));
 parallel.onResp(response(wx.OpenBusinessViewResp, oldTransferReq, { businessType: 'requestMerchantTransfer' }));
 assert.equal(parallelReceipts.length, 0); assert.equal(parallel.currentRequests.size, 3);
 // 无效参数、SDK不可用和原子写失败均保留旧轮；非OAuth不依赖OAuth journal可写。
 assert.equal(await parallel.openMerchantTransfer('invalid-successor', '', 'app', 'package'), 'invalid_content');
 assert.equal(await parallel.openMerchantTransfer('invalid-utf16-successor', 'merchant', 'app', '\uD800'), 'invalid_content');
 assert.equal(await parallel.shareWebPage('invalid-base64-successor', 'https://example.com', '', '', 'bad', 'session'), 'invalid_content');
 assert.equal(parallel.canResume('parallel-web-new'), true);
 installed = false; assert.equal(await parallel.authorize('uninstalled-successor'), 'not_installed'); installed = true;
 assert.equal(await parallel.authorize('uninstalled-successor'), 'invalid_content');
 rejectJournal = true; await assert.rejects(parallel.authorize('failed-successor'), /atomic journal rejected/);
 assert.equal(parallelJournal.requestId, 'parallel-auth-new'); assert.equal(parallel.canResume('parallel-auth-new'), true);
 assert.equal(await parallel.openMerchantTransfer('store-independent-transfer', 'merchant', 'app', 'package'), 'requested');
 assert.equal(parallel.cancel('store-independent-transfer'), true); assert.equal(parallelJournal.requestId, 'parallel-auth-new');
 rejectJournal = false;
 parallel.onResp(response(wx.SendMessageToWXResp, newWebReq)); assert.equal(parallelJournal.requestId, 'parallel-auth-new');
 parallel.onResp(response(wx.OpenBusinessViewResp, newTransferReq, { businessType: 'requestMerchantTransfer' }));
 assert.equal(parallelReceipts.length, 1, 'replaced second transfer stays stale');
 parallel.onResp(response(wx.SendAuthResp, newAuthReq, { state: newAuthReq.state, code: 'current-code' }));
 assert.equal(parallelReceipts.length, 2); assert.equal(parallelJournal, null);

 // 旧单条非OAuth journal仍可恢复；新OAuth接管journal后，旧非OAuth消费不能清它。
 for (const kind of ['share', 'merchant_transfer']) {
   const Legacy = fresh(); let legacyJournal = { requestId: 'legacy-' + kind, transaction: 'legacy-tx-' + kind, kind, state: '' };
   const legacy = Legacy.configure('legacy-app', mainContext, { load: () => legacyJournal, save: value => { legacyJournal = value; } });
   const legacyReceipts = []; legacy.addListener(r => legacyReceipts.push(r));
   assert.equal(legacy.canResume('legacy-' + kind), true);
   assert.equal(await legacy.authorize('legacy-successor-auth'), 'requested'); const auth = sent.at(-1);
   const Type = kind === 'share' ? wx.SendMessageToWXResp : wx.OpenBusinessViewResp;
   legacy.onResp(response(Type, { transaction: 'legacy-tx-' + kind }, { businessType: 'requestMerchantTransfer' }));
   assert.equal(legacyReceipts[0].requestId, 'legacy-' + kind); assert.equal(legacyJournal.requestId, 'legacy-successor-auth');
   legacy.onResp(response(wx.SendAuthResp, auth, { state: auth.state, code: 'legacy-current' })); assert.equal(legacyJournal, null);
 }
 // 取消通知和成功回执均先释放旧轮；重入第3轮后，第2轮不得再发送或清除第3轮。
 const Reentry = fresh(); let reentryJournal = null;
 const reentry = Reentry.configure('reentry-app', mainContext, { load: () => null, save: value => { reentryJournal = value; } });
 let thirdAuthorization; const reentryControls = [];
 reentry.addListener(() => {}, null, (id, status) => {
   reentryControls.push({ id, status });
   if (id === 'reentry-first') thirdAuthorization = reentry.authorize('reentry-third');
 });
 assert.equal(await reentry.authorize('reentry-first'), 'requested'); const firstReentryReq = sent.at(-1), beforeReentry = sent.length;
 assert.equal(await reentry.authorize('reentry-second'), 'cancelled'); assert.equal(await thirdAuthorization, 'requested');
 assert.equal(sent.length, beforeReentry + 1); assert.equal(reentryJournal.requestId, 'reentry-third');
 assert.deepEqual(reentryControls.map(value => value.id), ['reentry-first', 'reentry-second']);
 reentry.onResp(response(wx.SendAuthResp, firstReentryReq, { state: firstReentryReq.state, code: 'late-first' }));
 const thirdReentryReq = sent.at(-1); let receiptReentry;
 reentry.addListener(receipt => { if (receipt.requestId === 'reentry-third') receiptReentry = reentry.authorize('reentry-fourth'); });
 reentry.onResp(response(wx.SendAuthResp, thirdReentryReq, { state: thirdReentryReq.state, code: 'third' }));
 assert.equal(await receiptReentry, 'requested'); assert.equal(reentryJournal.requestId, 'reentry-fourth'); reentry.cancel('reentry-fourth');
 // 同share类型的图片准备也必须及时取消，不能等解码结束后反超新网页。
 let finishOldPacking; packingGate = new Promise(resolve => { finishOldPacking = resolve; });
 let preparingStatus; const preparing = parallel.shareImage('replaced-preparing-image', 'aGVsbG8=', 'session').then(status => preparingStatus = status);
 await flush(); packingGate = null;
 assert.equal(await parallel.shareWebPage('after-preparing-image', 'https://example.com', '', '', 'aA==', 'session'), 'requested');
 const afterPreparingReq = sent.at(-1); await flush(); assert.equal(preparingStatus, 'cancelled');
 finishOldPacking(); await preparing; await flush(); assert.equal(sent.at(-1), afterPreparingReq);
 parallel.onResp(response(wx.SendMessageToWXResp, afterPreparingReq));
 console.log('OHOS current-round regressions: parallel SDK waits, prompt cancellation, atomic OAuth replacement, legacy journal and callback reentry passed');
 const Slots = fresh(), slots = Slots.configure('host-app-id', mainContext), slotReceipts = [], slotCancellations = [];
 slots.addListener(value => slotReceipts.push(value), null, (id, status) => slotCancellations.push({ id, status }));
 const transferRequests = [];
 for (let index = 0; index < 66; index++) {
   assert.equal(await slots.openMerchantTransfer(`retry-transfer-${index}`, 'merchant', 'app', 'package'), 'requested');
   transferRequests.push(sent.at(-1));
 }
 assert.equal(slotCancellations.length, 65); assert.equal(slotCancellations[0].id, 'retry-transfer-0');
 assert.equal(slots.currentRequests.size, 1); assert.equal(slots.canResume('retry-transfer-0'), false);
 assert.equal(await slots.authorize('after-transfers-auth'), 'requested'); const stillActiveAuth = sent.at(-1);
 slots.onResp(response(wx.OpenBusinessViewResp, transferRequests[0], { businessType: 'requestMerchantTransfer', extMsg: '{"result":"success"}' }));
 assert.equal(slotReceipts.length, 0, 'replaced transfer receipt is ignored');
 assert.equal(slots.cancel('retry-transfer-0'), false); assert.equal(slots.canResume('after-transfers-auth'), true);
 slots.onResp(response(wx.OpenBusinessViewResp, transferRequests[65], { businessType: 'requestMerchantTransfer', extMsg: '{"result":"success"}' }));
 assert.equal(slotReceipts.at(-1).requestId, 'retry-transfer-65'); assert.equal(slotReceipts.at(-1).pageResult, 'success');
 assert(!('paid' in slotReceipts.at(-1)));
 slots.onResp(response(wx.SendAuthResp, stillActiveAuth, { state: stillActiveAuth.state, code: 'synthetic-code' }));
 assert.equal(slotReceipts.at(-1).requestId, 'after-transfers-auth');
 const slotModuleExports = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: slotModuleExports.exports, require: key => key === './WechatClient' ? { WechatClient: Slots } : render, Set });
 const delayedPage = new slotModuleExports.exports.WechatModule(), delayedControls = [], delayedStatuses = [];
 delayedPage.call('listen', '{}', value => delayedControls.push(value));
 accepted = 'delay'; delayedPage.call('authorize', JSON.stringify({ requestId: 'module-slow-old' }), value => delayedStatuses.push(value.status));
 const delayedPageAck = pendingSend;
 accepted = true; delayedPage.call('authorize', JSON.stringify({ requestId: 'module-slow-new' }), value => delayedStatuses.push(value.status));
 await flush(); assert.deepEqual(delayedStatuses, ['requested']); assert.equal(delayedControls.length, 1);
 assert.equal(delayedControls[0].requestId, 'module-slow-old'); assert.equal(delayedControls[0].status, 'cancelled');
 assert.equal(delayedPage.ids.has('module-slow-old'), false); assert.equal(delayedPage.submitting.has('module-slow-old'), false);
 delayedPageAck(true); await flush(); assert.deepEqual(delayedStatuses, ['requested']); assert.equal(delayedControls.length, 1);
 delayedPage.onDestroy();
 const slotPage = new slotModuleExports.exports.WechatModule(), moduleSubmissions = [], moduleControls = [];
 slotPage.call('listen', '{}', value => moduleControls.push(value));
 for (let index = 0; index < 66; index++) {
   slotPage.call('transfer', JSON.stringify({ requestId: `module-retry-${index}`, merchantId: 'merchant', appId: 'app', packageValue: 'package' }), value => moduleSubmissions.push(value.status));
   await flush();
 }
 assert.equal(moduleSubmissions.length, 66); assert(moduleSubmissions.every(value => value === 'requested'));
 assert.equal(moduleControls.length, 65); assert(moduleControls.every(value => value.status === 'cancelled' && !('errorCode' in value)));
 assert.equal(slotPage.ids.size, 1); assert.equal(slots.currentRequests.size, 1);
 slotPage.onDestroy(); assert.equal(slots.currentRequests.size, 0);

 const WebSlots = fresh(), webpageSlots = WebSlots.configure('web-app', { cacheDir: '/tmp' });
 const webpageReceipts = [], webpageRequests = [];
 webpageSlots.addListener(r => webpageReceipts.push(r));
 for (let index = 0; index < 66; index++) {
   assert.equal(await webpageSlots.shareWebPage(`retry-web-${index}`, 'https://example.com', '', '', 'aA==', 'session'), 'requested');
   webpageRequests.push(sent.at(-1));
 }
 assert.equal(webpageSlots.currentRequests.size, 1); assert.equal(webpageSlots.canResume('retry-web-64'), false);
 assert.equal(await webpageSlots.authorize('auth-after-web'), 'requested'); const webpageAuth = sent.at(-1);
 webpageSlots.onResp(response(wx.SendAuthResp, webpageRequests[65], { state: webpageAuth.state, code: 'wrong-kind' }));
 webpageSlots.onResp(response(wx.SendMessageToWXResp, webpageRequests[64])); assert.equal(webpageReceipts.length, 0);
 webpageSlots.onResp(response(wx.SendMessageToWXResp, webpageRequests[65])); assert.equal(webpageReceipts.at(-1).requestId, 'retry-web-65');
 assert.equal(webpageSlots.canResume('auth-after-web'), true);
 webpageSlots.onResp(response(wx.SendAuthResp, webpageAuth, { state: webpageAuth.state, code: 'auth-code' }));
 assert.equal(webpageReceipts.at(-1).requestId, 'auth-after-web');
 // Module负责懒配置和监听恢复；provider不能把注册/取消变成SDK初始化入口。
 const Lazy = fresh(), lazyExports = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: lazyExports.exports, require: key => key === './WechatClient' ? { WechatClient: Lazy } : render, Set });
 const beforeLazySends = sent.length, lazyContexts = [], lazyEvents = [], lazyStatuses = [];
 let configureFails = true, lazyContext = { cacheDir: '/lazy-main' };
 const lazy = new lazyExports.exports.WechatModule(() => {
   lazyContexts.push(lazyContext);
   if (configureFails) throw Error('configuration unavailable');
   return Lazy.configure('lazy-app', lazyContext);
 });
 assert.equal(lazyContexts.length, 0);
 const submitLazy = (method, id) => lazy.call(method, JSON.stringify({ requestId: id, merchantId: 'merchant', appId: 'app', packageValue: 'package' }), value => lazyStatuses.push(value.status));
 submitLazy('authorize', 'before-listen'); assert.equal(lazyStatuses.at(-1), 'unsupported');
 assert.equal(lazyContexts.length, 0); assert.equal(sent.length, beforeLazySends);
 lazy.call('listen', '{}', value => lazyEvents.push(value)); assert.equal(lazyEvents.at(-1).status, 'failed');
 submitLazy('transfer', 'configuration-still-fails'); assert.equal(lazyStatuses.at(-1), 'failed');
 const beforeInvalidConfigure = lazyContexts.length;
 lazy.call('transfer', '{broken', value => assert.equal(value.status, 'invalid_content'));
 submitLazy('unknown-method', 'unknown'); submitLazy('cancel', 'not-owned'); lazy.call('unlisten', '{}', null);
 assert.equal(lazyContexts.length, beforeInvalidConfigure); assert.equal(sent.length, beforeLazySends);
 configureFails = false; submitLazy('authorize', 'after-unlisten'); assert.equal(lazyStatuses.at(-1), 'unsupported');
 assert.equal(lazyContexts.length, beforeInvalidConfigure, 'unlisten revokes deferred initialization');
 configureFails = true; lazy.call('listen', '{}', value => lazyEvents.push(value)); configureFails = false;
 submitLazy('authorize', 'lazy-auth'); await flush(); assert.equal(lazyStatuses.at(-1), 'requested');
 const lazyAuth = sent.at(-1), lazyClient = Lazy.current();
 lazyClient.onResp(response(wx.SendAuthResp, lazyAuth, { state: lazyAuth.state, code: 'lazy-code' }));
 assert.equal(lazyEvents.at(-1).requestId, 'lazy-auth');
 lazyContext = { cacheDir: '/lazy-child' }; submitLazy('transfer', 'lazy-transfer'); await flush();
 assert.equal(sentContexts.at(-1), lazyContext, 'every request refreshes the requesting Ability context');
 configureFails = true; const beforeCancelConfigure = lazyContexts.length;
 submitLazy('cancel', 'lazy-transfer'); assert.equal(lazyStatuses.at(-1), 'cancelled');
 assert.equal(lazyContexts.length, beforeCancelConfigure, 'cancel uses its existing client even when provider is unavailable');
 configureFails = false; submitLazy('authorize', 'before-listener-replacement'); await flush();
 const beforeReplacementReq = sent.at(-1); configureFails = true;
 const replacementEvents = [];
 lazy.call('listen', '{}', value => replacementEvents.push(value)); assert.equal(replacementEvents.at(-1).status, 'failed');
 lazyClient.onResp(response(wx.SendAuthResp, beforeReplacementReq, { state: beforeReplacementReq.state, code: 'replacement-pending-code' }));
 assert.equal(replacementEvents.at(-1).requestId, 'before-listener-replacement', 'failed configuration retains the latest desired callback');
 assert.equal(lazyEvents.at(-1).requestId, 'lazy-auth', 'replaced callbacks must stop receiving in-flight receipts');
 configureFails = false; submitLazy('authorize', 'lazy-replacement'); await flush(); const replacementReq = sent.at(-1);
 lazyClient.onResp(response(wx.SendAuthResp, replacementReq, { state: replacementReq.state, code: 'replacement-code' }));
 assert.equal(replacementEvents.at(-1).requestId, 'lazy-replacement'); assert.equal(lazyEvents.at(-1).requestId, 'lazy-auth');
 lazy.onDestroy(); const afterDestroyConfigure = lazyContexts.length;
 submitLazy('transfer', 'after-destroy'); assert.equal(lazyStatuses.at(-1), 'cancelled'); assert.equal(lazyContexts.length, afterDestroyConfigure);

 // 默认current()模式同样先listen；稍后出现client后可恢复，不引入第二份配置。
 const Default = fresh(), defaultExports = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: defaultExports.exports, require: key => key === './WechatClient' ? { WechatClient: Default } : render, Set });
 const defaultModule = new defaultExports.exports.WechatModule(), defaultEvents = [], defaultStatuses = [];
 defaultModule.call('authorize', JSON.stringify({ requestId: 'default-before-listen' }), value => defaultStatuses.push(value.status));
 assert.equal(defaultStatuses.at(-1), 'unsupported');
 defaultModule.call('listen', '{}', value => defaultEvents.push(value)); assert.equal(defaultEvents.at(-1).status, 'unsupported');
 const defaultClient = Default.configure('default-app', mainContext);
 defaultModule.call('authorize', JSON.stringify({ requestId: 'default-recovered' }), value => defaultStatuses.push(value.status));
 await flush(); assert.equal(defaultStatuses.at(-1), 'requested'); const defaultReq = sent.at(-1);
 defaultClient.onResp(response(wx.SendAuthResp, defaultReq, { state: defaultReq.state, code: 'default-code' }));
 assert.equal(defaultEvents.at(-1).requestId, 'default-recovered'); defaultModule.onDestroy();

 // 失败listen必须保留原restoredRequestId；恢复可同步回放并销毁，后续请求不能越过释放提交。
 const Recovery = fresh(), recoveryClient = Recovery.configure('recovery-app', mainContext), recoveryExports = { exports: {} };
 vm.runInNewContext(moduleOutput, { exports: recoveryExports.exports, require: key => key === './WechatClient' ? { WechatClient: Recovery } : render, Set });
 assert.equal(await recoveryClient.authorize('restored-during-recovery'), 'requested'); const recoveryReq = sent.at(-1);
 recoveryClient.onResp(response(wx.SendAuthResp, recoveryReq, { state: recoveryReq.state, code: 'buffered-recovery-code' }));
 let recoveryFails = true;
 const recoveryModule = new recoveryExports.exports.WechatModule(() => { if (recoveryFails) throw Error('recovery unavailable'); return recoveryClient; });
 const recoveredEvents = [], recoveryStatuses = [];
 recoveryModule.call('listen', JSON.stringify({ restoredRequestId: 'restored-during-recovery' }), value => {
   recoveredEvents.push(value);
   if (value.requestId === 'restored-during-recovery') recoveryModule.onDestroy();
 });
 assert.equal(recoveredEvents.at(-1).status, 'failed'); recoveryFails = false;
 const beforeRecoverySend = sent.length;
 recoveryModule.call('transfer', JSON.stringify({ requestId: 'cannot-cross-destroy', merchantId: 'merchant', appId: 'app', packageValue: 'package' }), value => recoveryStatuses.push(value.status));
 assert.equal(recoveredEvents.at(-1).requestId, 'restored-during-recovery'); assert.equal(recoveryStatuses.at(-1), 'cancelled');
 assert.equal(sent.length, beforeRecoverySend); assert.equal(recoveryModule.baseDestroyed, true);
 // OAuth清理失败仍逐类释放同页分享/转账，最后抛原错；移owner和基类销毁始终执行。
 const ReleaseAll = fresh(), releaseAllExports = { exports: {} }; let releaseAllJournal = null, releaseAllFails = false;
 const releaseAllError = Error('release-all journal unavailable');
 const releaseAllClient = ReleaseAll.configure('release-all-app', mainContext, {
   load: () => null,
   save: value => { if (value === null && releaseAllFails) throw releaseAllError; releaseAllJournal = value; }
 });
 vm.runInNewContext(moduleOutput, { exports: releaseAllExports.exports, require: key => key === './WechatClient' ? { WechatClient: ReleaseAll } : render, Set });
 const releaseAllPage = new releaseAllExports.exports.WechatModule(), releaseAllEvents = [];
 releaseAllPage.call('listen', '{}', value => releaseAllEvents.push(value));
 releaseAllPage.call('authorize', JSON.stringify({ requestId: 'release-all-auth' }), null); await flush(); const releaseAllAuth = sent.at(-1);
 releaseAllPage.call('webpage', JSON.stringify({ requestId: 'release-all-share', url: 'https://example.com', title: '', description: '', thumbnail: 'aA==', scene: 'session' }), null);
 await flush(); const releaseAllShare = sent.at(-1);
 releaseAllPage.call('transfer', JSON.stringify({ requestId: 'release-all-transfer', merchantId: 'merchant', appId: 'app', packageValue: 'package' }), null);
 await flush(); const releaseAllTransfer = sent.at(-1);
 assert.equal(releaseAllPage.ids.size, 3); releaseAllFails = true;
 assert.throws(() => releaseAllPage.onDestroy(), error => error === releaseAllError);
 assert.equal(releaseAllPage.baseDestroyed, true); assert.equal(releaseAllPage.ids.size, 0);
 assert.equal(releaseAllJournal.requestId, 'release-all-auth'); assert.equal(releaseAllClient.canResume('release-all-auth'), true);
 assert.equal(releaseAllClient.canResume('release-all-share'), false); assert.equal(releaseAllClient.canResume('release-all-transfer'), false);
 releaseAllClient.onResp(response(wx.SendMessageToWXResp, releaseAllShare));
 releaseAllClient.onResp(response(wx.OpenBusinessViewResp, releaseAllTransfer, { businessType: 'requestMerchantTransfer' }));
 releaseAllFails = false;
 releaseAllClient.onResp(response(wx.SendAuthResp, releaseAllAuth, { state: releaseAllAuth.state, code: 'released-owner-code' }));
 assert.equal(releaseAllEvents.length, 0, 'destroyed listener cannot receive any late receipt');
 const releaseAllRestored = []; releaseAllClient.addListener(value => releaseAllRestored.push(value));
 assert.equal(releaseAllRestored.length, 1); assert.equal(releaseAllRestored[0].requestId, 'release-all-auth'); assert.equal(releaseAllJournal, null);
 console.log('OHOS lazy Module: deferred configuration, retry/listener replacement, cleanup without provider, context refresh, default current and restored-ID synchronous disposal passed');
 console.log('OHOS per-kind current rounds: 66 transfer/webpage retries, stale receipt isolation, separate cancellation controls and bounded page ownership passed');
 console.log('OHOS request context, OAuth state, SDK kind/transaction, validation and image file lifecycle passed');
})().catch(e => { console.error(e); process.exitCode = 1; });

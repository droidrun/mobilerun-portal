// Portal host for the Skydive protocol (adapted from joyride's peer.mjs).
// Media, signaling and Android input stay in Kotlin. Only JSON crosses this boundary.
const pending = new Map(), alarms = new Map();
let serial = 0, stream, session, picture, voice, ink;
function setTimeout(callback, ms) {
  const id = ++serial;
  alarms.set(id, callback);
  alarm(id, ms);
  return {id, unref() {}};
}
function clearTimeout(timer) {
  if (timer && alarms.delete(timer.id)) cancelAlarm(timer.id);
}
class AbortController {
  signal = {aborted:false};
  abort() {
    this.signal.aborted = true;
    this.signal.cancel?.();
  }
}
const timers = {setTimeout(ms, _, {signal}) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(resolve, ms);
    signal.cancel = () => { clearTimeout(timer); reject(Error('Cancelled')); };
  });
}};
const Buffer = {byteLength: utf8Size};
const console = {error(...parts) { log(parts.map(String).join(' ')); }};
function finish(error) {
  endCall(Boolean(error), error?.code === 'SKYDIVE_ACCESS', error ? String(error.message ?? error) : '');
}
function call(_, {method, params}) {
  if (method === 'skydive_frame') return Promise.resolve(picture);
  if (method === 'skydive_key_frame' || method === 'skydive_stop') return Promise.resolve(true);
  if (method === 'skydive_open') return Promise.resolve({
    app:'phone', stream_id:randomUUID(), cursor:true, foreground:true, live_voice:voice, ink,
  });
  const id = ++serial;
  return new Promise(resolve => {
    pending.set(id, resolve);
    dispatch(id, method, JSON.stringify(params));
  });
}
async function start(config) {
  ink = config.ink === true;
  voice = config.task === '';
  stream = await openSkydive('phone', call, undefined, {sessionId:randomUUID()}, finish);
  session = typedSession({
    voice, instruction:voice ? undefined : config.task,
    send:event => sendMessage(JSON.stringify(event)), ready:activate, close:finish,
    redirect:stream.redirect, linkChanged:() => stream.redirect({forgetPictures:true}),
    commands:stream.receive, onLabel:stream.announce,
  });
  session.answer({session:{id:config.id},transport:{type:'webrtc',sdp:'native'}});
}
// Typed steering while a session runs. One submission at a time; never replayed.
async function steer(text) {
  try {
    await session.append(text);
    steered(true, '');
  } catch (error) {
    steered(false, String(error?.message ?? error));
  }
}
async function receiveNative({type, value, id}) {
  if (type === 'start') return start(value);
  if (type === 'alarm') {
    const fn = alarms.get(id);
    alarms.delete(id);
    fn?.();
  } else if (type === 'reply') {
    const resolve = pending.get(id);
    pending.delete(id);
    resolve?.(value);
  } else if (type === 'frame') {
    picture = {...value, mimeType:'video/avc',data:true};
    await stream.next({video:true});
  } else if (type === 'event') {
    await session.receive(value);
  } else if (type === 'interrupt') stream?.redirect({forgetPictures:true});
  else if (type === 'steer') return steer(value);
  else if (type === 'stop') session?.disconnect();
}
globalThis.pump = () => { receiveNative(JSON.parse(takeMessage())).catch(finish); };

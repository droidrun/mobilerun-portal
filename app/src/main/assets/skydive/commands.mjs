// Desktop wire format. Keep partial updates, safety holds and result receipts
// independent of device RPCs. Only a complete ready command can reach execute.

// Only errors from local decoding can be recovered without uncertainty
// about whether Android has already acted. RPC and envelope errors are fatal.
export class InvalidCommand extends Error {}

// The Swift decoder reads independent nested containers for the two
// axes. A relative move needs a known cursor on this Android window.
function axis(value, origin) {
  const {absolute, relative} = value ?? {};
  if (Number.isSafeInteger(absolute) && absolute >= 0 && relative === undefined) return absolute;
  if (Number.isSafeInteger(relative) && absolute === undefined && origin !== undefined) {
    const position = origin + relative;
    if (Number.isSafeInteger(position) && position >= 0) return position;
  }
  throw new InvalidCommand('Invalid or unanchored move axis');
}

// Ink points arrive as picture-pixel strings, distinct from pointer axes.
// Only a finished annotation crosses the device boundary. Never treat an
// unsupported tool (e.g. selection or paste) as an Android input command.
export function desktopInk(command, frame) {
  if (command.type === 'computer.annotations.clear') return {clear:true};
  const {tool, points, text, color, gesture, size} = command;
  const writing = tool === 'text1';
  if ((!writing && !/^pen[2-7]?$/.test(typeof tool === 'string' ? tool : '')) ||
      (gesture != null && gesture !== 'stroke') || !Array.isArray(points) ||
      !points.length || points.length > 4096 || (size != null && (!Number.isFinite(size) || size <= 0)))
    throw new InvalidCommand('Unsupported ink');
  if (writing && (typeof text !== 'string' || !text.trim() || text.length > 8192 || points.length !== 1))
    throw new InvalidCommand('Invalid ink text');
  const xy = [];
  for (const value of points) {
    const pair = typeof value === 'string' && /^(\d{1,5}),(\d{1,5})$/.exec(value);
    if (!pair || +pair[1] >= frame.width || +pair[2] >= frame.height)
      throw new InvalidCommand('Invalid ink point');
    xy.push(+pair[1], +pair[2]);
  }
  const tint = typeof color === 'string' && /^(#[\da-f]{6}|[a-z]{1,16})$/i.test(color) ? color : (writing ? 'white' : 'blue');
  return {xy, color:tint, size:size ?? (writing ? 24 : 4), ...(writing && {text})};
}

// The wire can split a chord across batches. Keep modifiers virtual until
// the press so Android can send a balanced key sequence in one dispatch.
function modifier(key) {
  if (typeof key !== 'string') return;
  const name = key.toLowerCase().replace(/^(left|right)_?|_?(left|right)$/, '');
  if (name === 'shift') return name;
  if (name === 'alt' || name === 'option') return 'option';
  if (name === 'ctrl' || name === 'control') return 'ctrl';
  if (['cmd','command','meta','super'].includes(name)) return 'cmd';
}

const shortcuts = new Map([
  ['select_all','ctrl+a'], ['undo','ctrl+z'], ['redo','ctrl+shift+z'],
  ['copy','ctrl+c'], ['cut','ctrl+x'], ['paste','ctrl+v'],
]);

function chord(raw, held) {
  const parts = raw.toLowerCase().split('+');
  const key = parts.pop();
  const mods = new Set([...held, ...parts.map(modifier)]);
  if (mods.has(undefined) || mods.size !== held.length + parts.length) return;
  const shift = mods.delete('shift') ? 'shift+' : '';
  if (mods.size > 1) return;
  const [mod] = mods;
  if (mod === 'ctrl' || mod === 'cmd') {
    if (key === 'z') return 'ctrl+' + shift + 'z';
    if (!shift && /^[acxv]$/.test(key)) return 'ctrl+' + key;
    if (!shift && key === 'y') return 'ctrl+shift+z';
  }
  if (!mod && !shift) {
    if (key === 'backspace' || key === 'delete') return 'BackSpace';
    if (/^forward_?delete$/.test(key)) return 'Delete';
  }
  // Option moves by word and Command moves to a line or document edge.
  const direction = key.replace(/^arrow_?|_?arrow$/, '');
  const arrow = /^(left|right|up|down)$/.test(direction) ? direction : undefined;
  if (arrow && mod === 'cmd') {
    const edge = arrow === 'left' || arrow === 'up' ? 'Home' : 'End';
    return (arrow === 'up' || arrow === 'down' ? 'ctrl+' : '') + shift + edge;
  }
  if (mod === 'option' && arrow !== 'left' && arrow !== 'right') return;
  const motion = arrow ?? (key === 'home' || key === 'end' ? key : undefined);
  if (!motion || mod === 'cmd') return;
  return (mod ? 'ctrl+' : '') + shift + motion[0].toUpperCase() + motion.slice(1);
}

export function editorKey({type, name, key, character, button}, held) {
  if ((type === 'computer.press' || type === 'computer.hotkey') &&
      (button != null || (type === 'computer.hotkey' ? key != null || character != null : name != null)))
    throw new InvalidCommand('Ambiguous key command');
  if (type === 'computer.hold' || (held.length && type === 'computer.release')) {
    if (button != null || character != null) throw new InvalidCommand('Ambiguous key change');
    if (type === 'computer.release' && key == null) return {held:[]};
    const value = modifier(key);
    if (!value || held.includes(value) !== (type === 'computer.release'))
      throw new InvalidCommand('Invalid modifier transition');
    return {held:type === 'computer.hold' ? [...held,value] : held.filter(m => m !== value)};
  }
  if (type === 'computer.press' && (key == null) !== (character == null) && button == null) {
    // Preserve Android's existing Back binding. Option+Left is editor motion.
    if (!held.length && typeof key === 'string' && key.toLowerCase() === 'alt+left') return;
    const value = key ?? character;
    if (typeof value === 'string' && (key != null || /^[a-z]$/i.test(value))) {
      const mapped = chord(value, held);
      if (mapped) return {key:mapped};
    }
    if (typeof key === 'string' && key.includes('+')) throw new InvalidCommand('Unsupported keyboard chord');
  }
  if (held.length) throw new InvalidCommand('Unsupported input while holding a modifier');
  if (type === 'computer.hotkey' && shortcuts.has(name)) return {key:shortcuts.get(name)};
}

export function desktopCommand(command, cursor, frame) {
  const {type, x, y, button, dx, dy, key, character} = command;
  switch (type) {
    case 'computer.move':
      return {command:'move ' + axis(x, cursor?.x) + ',' + axis(y, cursor?.y)};
    case 'computer.click':
      if (x !== undefined || y !== undefined || !['left','right'].includes(button)) break;
      return {command:button === 'right' ? 'rightclick' : 'click'};
    case 'computer.press':
      if (key == null && typeof character === 'string' && /^[A-Za-z0-9]$/.test(character))
        return {command:'key ' + character};
      if (character != null || typeof key !== 'string' || !/^[A-Za-z0-9_+]+$/.test(key)) break;
      return {command:'key ' + key};
    case 'computer.scroll': {
      // Desktop reads only signed deltas. Extra fields never move the pointer.
      if (!Number.isSafeInteger(dx) || !Number.isSafeInteger(dy)) break;
      if (!dx && !dy) return {noop:true};
      // Android accepts a single in-frame motion per observation. Preserve
      // the direction of a long diagonal without issuing blind extra swipes.
      const scale = Math.max(1, Math.abs(dx) / (frame.width - 1), Math.abs(dy) / (frame.height - 1));
      return {command:'scroll ' + Math.round(dy / scale) + ',' + Math.round(dx / scale)};
    }
  }
  throw new InvalidCommand('Unsupported or invalid desktop command');
}

export function commandEvents(execute, stop, resetCursor, endVoiceTurn, holding) {
  let lastBatch, serial = 0, busy = false, check, revision = 0;
  let tail, waiting = 0;
  const deferredReports = [];
  const pending = new Map(), completed = new Set();
  // A sleep can own the queue while a ready modifier is waiting to run.
  // Track those holds until dispatch takes over or the sequence is cancelled.
  const queuedHolds = new Set();
  function identifier(id) {
    if (typeof id !== 'string' || !id.length || id.length > 256) throw Error('Invalid event identifier');
    return id;
  }
  // A new instruction or safety hold can arrive during an Android gesture.
  // Finish that one dispatch, but never run the remainder of the old batch.
  function interrupt({voiceStop = false} = {}) {
    revision++;
    queuedHolds.clear();
    resetCursor(voiceStop && pending.size === 0);
    // Keep only IDs. Late deltas and final updates can still arrive after
    // steering, a window change, a safety hold or a temporary link loss.
    for (const id of pending.keys()) pending.set(id, null);
  }
  // A cancelled or skipped transition must not turn a drag into a stationary
  // long press, or leave Command down for an unrelated letter.
  function breaksSequence(type) {
    if (!type || ['computer.move','computer.drag','computer.release'].includes(type)) return true;
    if (!['computer.hold','computer.press','computer.hotkey','computer.sleep'].includes(type)) return false;
    return holding() === 'editing' || tail?.kind === 'editing' || queuedHolds.size > 0;
  }
  // Account for every preview and completion in wire order before
  // waiting for Home. A later batch can extend a stroke that began
  // after an earlier ready command, even while that command is pending.
  function collect(updates, skip) {
    const ready = [];
    for (const update of updates) {
      const {op, command_id, command} = update;
      const id = identifier(command_id);
      const terminal = command?.type === 'computer.stop' || command?.type === 'computer.hangup';
      if (completed.has(id)) throw Error('Command already ended');
      if (completed.size >= 65536 || (!pending.has(id) && pending.size >= 128)) throw Error('Command session limit reached');
      if (skip && !(op === 'ready' && terminal)) {
        if (op === 'begin' || op === 'delta') pending.set(id, null);
        else {
          if (op === 'ready') ready.push({id});
          pending.delete(id);
          completed.add(id);
        }
        continue;
      }
      const previous = pending.get(id);
      const stamp = update.input_video_capture_ntp_ms ?? previous?.stamp;
      if (op === 'cancelled') {
        if (breaksSequence(previous?.type)) interrupt();
        pending.delete(id);
        completed.add(id);
        continue;
      }
      if (previous === null && !terminal) {
        if (op === 'delta') continue;
        if (op !== 'ready') throw Error('Invalid command update');
        pending.delete(id);
        completed.add(id);
        ready.push({id});
        continue;
      }
      if (op === 'begin' && previous === undefined) {
        pending.set(id, {stamp, type:update.command_type, text:'', points:0});
        continue;
      }
      if (op === 'delta' && previous?.type === 'computer.ink' && update.field === 'points') {
        // Drawing previews can stream ahead of the ready command. Only
        // count their points. A cancelled drawing must leave no mark.
        if (!Array.isArray(update.append) || update.append.some(p => typeof p !== 'string') ||
            (previous.points += update.append.length) > 4096) throw Error('Invalid ink preview');
        continue;
      }
      if (op === 'delta' && previous && update.field === 'text' && typeof update.append === 'string') {
        if (previous.type !== undefined && !['computer.text','computer.label','computer.ink'].includes(previous.type)) throw Error('Unexpected typing preview');
        if (previous.text.length + update.append.length > 8192) throw Error('Oversized typing command');
        previous.text += update.append;
        continue;
      }
      if (op !== 'ready') throw Error('Invalid command update');
      pending.delete(id);
      completed.add(id);
      // Previews are speculative. Only the ready body can authorize input.
      if (!command || (previous?.type !== undefined && previous.type !== command.type) ||
          (previous?.text && !['computer.text','computer.label','computer.ink'].includes(command.type))) throw Error('Missing or conflicting command');
      if (command.type === 'computer.hold') queuedHolds.add(id);
      ready.push({id, command, stamp, terminal});
      if (terminal && (command.type === 'computer.hangup' || !endVoiceTurn)) break;
    }
    return ready;
  }
  // The peer can split a gesture or edit between batches while Android
  // is still acknowledging the previous step. A standalone sleep delays
  // the next batch too. Stop and hangup always go straight to deliver.
  function continuation(ready) {
    const types = ready.filter(e => e.command).map(e => e.command.type);
    if (!types.length || (busy && !tail)) return;
    if (ready.some(entry => entry.terminal)) return;
    // Serialize a relative pause with input behind it, including batches
    // that contain no gesture (Back, text, etc.). Dispatch still checks
    // the revision and observation after the wait.
    if (tail?.kind === 'sleep' || (!tail && !holding() && types.includes('computer.sleep'))) return 'sleep';
    if ((!tail || tail.kind === 'ink') &&
        types.every(type => type === 'computer.ink' || type === 'computer.annotations.clear')) return 'ink';
    let kind = tail?.kind ?? holding() ?? 'start';
    for (const {command} of ready) {
      if (!command) continue;
      const {type} = command;
      // Schedule dependent batches without interpreting modifier transitions
      // here. Only dispatch sees which earlier presses Android accepted.
      if (kind === 'editing' && ['computer.sleep','computer.release','computer.press'].includes(type)) continue;
      if ((kind === 'start' || kind === 'editing') && (type === 'computer.hold' ||
          (type === 'computer.press' && typeof command.key === 'string' && chord(command.key, [])) ||
          (type === 'computer.hotkey' && shortcuts.has(command.name)))) kind = 'editing';
      else if (kind === 'editing' && type === 'computer.text') kind = 'done';
      else if (kind === 'start' && type === 'computer.move') kind = 'aim';
      else if ((kind === 'start' || kind === 'aim') && type === 'computer.drag') kind = 'held';
      else if (kind === 'held' && (type === 'computer.sleep' || type === 'computer.move')) continue;
      else if ((kind === 'held' && type === 'computer.release') ||
               (kind === 'aim' && type === 'computer.click')) kind = 'done';
      else return;
    }
    return kind;
  }
  async function receive(event, report, skip) {
    if (event.type === 'computer.safety.started') {
      if (check) throw Error('Overlapping safety checks');
      check = identifier(event.check_id);
      interrupt();
      return;
    }
    if (event.type === 'computer.safety.finished') {
      if (!check || check !== event.check_id || event.outcome !== 'allowed') {
        await stop();
        throw Error('Safety check did not allow execution');
      }
      check = undefined;
      return;
    }
    if (check) throw Error('Command delivery paused');
    const {batch_seq:batch, updates} = event;
    if (event.type !== 'computer.commands' || !Number.isSafeInteger(batch) || batch < 0 ||
        (lastBatch !== undefined && batch !== lastBatch + 1) ||
        !Array.isArray(updates) || updates.length > 128) throw Error('Invalid command batch');
    lastBatch = batch;
    const started = skip ? -1 : revision;
    const ready = collect(updates, skip);
    const kind = continuation(ready);
    if (!kind) return deliver(ready, report, started);
    if (waiting + ready.length > 128) throw Error('Too many pending command updates');
    waiting += ready.length;
    const prior = tail;
    const current = {kind, ...Promise.withResolvers()};
    tail = current;
    try {
      if (prior) await prior.promise;
      // deliver checks the original revision and the adapter revalidates
      // the picture before sending anything to Home.
      return await deliver(ready, report, started);
    } catch (error) {
      interrupt();
      throw error;
    } finally {
      waiting -= ready.length;
      if (tail === current) tail = undefined;
      current.resolve();
    }
  }
  async function deliver(ready, report, started) {
    const occupied = busy;
    busy = true;
    const results = [];
    const wheel = new Set();
    // Only consecutive ready commands in this delivery can form a double tap.
    let tap;
    function acknowledge(command_id, status, terminal = false) {
      const result = {command_id, status};
      if (status === 'skipped') result.code = 'stale_context';
      if (status === 'failed') result.code = 'invalid_command';
      if (!report) results.push(result);
      else if (occupied && !terminal) {
        // Keep unrelated input out of the gesture. Don't report a skipped
        // command ahead of the gesture still being dispatched.
        if (deferredReports.length >= 128) throw Error('Command session limit reached');
        deferredReports.push(() => report(result, false));
      } else report(result, terminal);
    }
    // Revoke input before returning an answer, even if this batch also
    // contains an action after the label. Never replay those actions.
    async function finish(id) {
      interrupt();
      const released = stop(true);
      try { acknowledge(id, 'succeeded', true); }
      finally { await released; }
    }
    try {
      for (const {id, command, stamp, terminal} of ready) {
        if (command?.type === 'computer.hold') queuedHolds.delete(id);
        const previousTap = tap;
        tap = undefined;
        if (!command || (started !== revision && !terminal)) {
          acknowledge(id, 'skipped');
          continue;
        }
        // Mac Live Voice can send several stops on the same channel. End
        // this sequence, including pending previews and the rest of this
        // batch. A hangup still releases the whole session immediately.
        if (command.type === 'computer.stop' && endVoiceTurn) {
          interrupt({voiceStop:true});
          endVoiceTurn();
          acknowledge(id, 'succeeded');
          continue;
        }
        if (terminal) { await finish(id); break; }
        if (!Number.isSafeInteger(stamp)) throw Error('Invalid command update');
        // A burst of wheel deltas can refer to the same picture. Never
        // act twice on a spent observation.
        if (occupied || (command.type === 'computer.scroll' && wheel.has(stamp))) {
          if (breaksSequence(command.type)) interrupt();
          acknowledge(id, 'skipped');
          continue;
        }
        const result = await execute(command, ++serial, stamp, previousTap);
        tap = result.tap;
        if (result.yielded) { await finish(id); break; }
        if (command.type === 'computer.scroll' && !result.noop) wheel.add(stamp);
        // Commit a result before attempting the next update. A later
        // unsupported command must not erase an already executed action.
        acknowledge(id, result.invalid ? 'failed' : result.interrupted ? 'skipped' : 'succeeded');
      }
      // Only the line-based local viewer needs a batch return value.
      if (!report) return {type:'computer.command.results', results, held_modifiers:[]};
    } finally {
      if (!occupied) {
        busy = false;
        for (const send of deferredReports.splice(0)) send();
      }
    }
  }
  return {receive, interrupt, get paused() { return Boolean(check); }, get revision() { return revision; }};
}

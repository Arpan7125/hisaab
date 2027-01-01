const $ = (id) => document.getElementById(id);
const WORDS = { sent: 'Message', done: 'Booked', again: 'Repeated', refused: 'Refused', stop: 'Crash', aside: 'Set aside' };
const rupees = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });

let room = sessionStorage.getItem('hisaab-room');
let state = null;
let turn = 0; // answers to older questions are ignored
let timer;
let sending = false;
let ended = false;
let note = ''; // stays until the visitor does something
let hiddenSince = document.hidden ? Date.now() : 0;

function make(tag, props = {}, ...children) {
  const element = Object.assign(document.createElement(tag), props);
  element.append(...children);
  return element;
}

function trouble(text = note) {
  if ($('problem').textContent !== text) $('problem').textContent = text;
  $('problem').hidden = !text;
}

async function ask(path, method = 'GET', body = undefined) {
  const slow = setTimeout(() => { $('slow').hidden = false; }, 3000);
  try {
    const response = await fetch(`demo/rooms${path}`, { method, body: body && JSON.stringify(body), signal: AbortSignal.timeout(20_000) });
    const reply = await response.json().catch(() => null);
    if (!response.ok || !reply) throw Object.assign(new Error(reply?.error ?? 'The server did not answer properly.'), { status: response.status });
    return reply;
  } finally {
    clearTimeout(slow);
    $('slow').hidden = true;
  }
}

function later() {
  clearTimeout(timer);
  // A forgotten tab stops asking, so that its place goes to somebody else.
  if (ended || (document.hidden && Date.now() - hiddenSince > 5 * 60_000)) return;
  timer = setTimeout(() => (room ? refresh() : open()), !room ? 10_000 : state?.busy ? 250 : 20_000);
}

async function refresh() {
  const mine = ++turn;
  try {
    const reply = await ask(`/${room}`);
    if (mine !== turn) return;
    trouble();
    draw(reply);
  } catch (error) {
    if (mine !== turn) return;
    if (error.status === 404 && !state) { // the books from before a reload
      room = null;
      return open();
    }
    if (error.status === 404) end();
    else trouble('The connection is lost. Trying again.');
  }
  later();
}

function end() {
  ended = true;
  trouble('These books are closed, because nobody used them for a while. Press "Start with new books".');
}

async function open() {
  clearTimeout(timer);
  const mine = ++turn;
  const old = room;
  try {
    const reply = await ask(old ? `?instead=${encodeURIComponent(old)}` : '', 'POST');
    if (mine !== turn) return;
    room = reply.room;
    ended = false;
    sessionStorage.setItem('hisaab-room', room);
    trouble();
    $('log').replaceChildren();
    state = null;
    draw(reply);
  } catch (error) {
    if (mine !== turn) return;
    const why = error.status ? error.message : 'The server cannot be reached.';
    trouble(old ? why : `${why} Trying again by itself.`);
  }
  later();
}

/** Does something that takes a moment, and follows it to the end. */
async function act(path, body) {
  if (!state || ended || sending || state.busy) return;
  clearTimeout(timer);
  const mine = ++turn;
  sending = true;
  note = '';
  buttons();
  try {
    const reply = await ask(`/${room}${path}`, 'POST', body);
    if (mine !== turn) return;
    trouble();
    draw(reply);
    if (matchMedia('(max-width: 56rem)').matches) {
      $('happened').scrollIntoView({ behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
    }
  } catch (error) {
    if (mine !== turn) return;
    if (error.status === 404) end();
    else {
      note = error.status ? error.message : 'It is not clear whether that arrived. Look at the log before you try again.';
      trouble();
      state.busy = true; // look again soon
    }
  } finally {
    sending = false;
    buttons();
  }
  later();
}

function buttons() {
  const wait = !state || sending || state.busy || ended;
  for (const b of document.querySelectorAll('[data-trouble], #pay button')) b.setAttribute('aria-disabled', wait);
}

function draw(next) {
  const before = state;
  state = next;
  if (!$('accounts').children.length) {
    $('accounts').append(...next.accounts.map((a) => make('tr', {}, make('th', { scope: 'row' }, a.name), make('td'))));
    for (const id of ['from', 'to']) $(id).append(...next.accounts.map((a) => make('option', {}, a.name)));
    $('to').selectedIndex = 1;
  }
  next.accounts.forEach((a, i) => {
    const cell = $('accounts').children[i].lastChild;
    const change = before ? Number(a.balance) - Number(before.accounts[i].balance) : 0;
    if (change || !next.busy) cell.className = '';
    if (change) cell.className = change > 0 ? 'up' : 'down';
    cell.textContent = rupees.format(a.balance);
  });
  $('total').textContent = rupees.format(next.total);
  $('check').textContent = next.balanced ? 'The books add up. No money was made or lost.' : 'The books do not add up. Please report this.';
  $('check').classList.toggle('wrong', !next.balanced);
  log(before?.log ?? [], next.log, Boolean(before));
  $('empty').hidden = next.log.length > 0;
  buttons();
}

/** Newest first. Only what is new is added, so that a screen reader reads each line once. */
function log(old, now, animate) {
  const last = old.length;
  let fresh = now.slice(last);
  if (last && (now.length < last || now[last - 1].text !== old[last - 1].text || now[0].text !== old[0].text)) {
    $('log').replaceChildren(); // old lines fell out
    fresh = now;
  }
  for (const line of fresh) {
    $('log').prepend(make('li', { className: `${line.kind}${animate ? ' new' : ''}` }, make('b', {}, WORDS[line.kind]), make('span', {}, line.text)));
  }
}

$('pay').onsubmit = (event) => {
  event.preventDefault();
  const amount = $('amount').value.trim().replaceAll(',', '').replace(/^₹\s*/, '').replace(/(\.\d)$/, '$10');
  if ($('from').value === $('to').value) return trouble('Choose two different people.');
  if (!/^\d+(\.\d\d)?$/.test(amount)) return trouble('Write the amount like 120 or 120.50.');
  return act('/payments', { from: $('from').value, to: $('to').value, amount: amount.replace(/^0+(?=\d)/, '') });
};
for (const b of document.querySelectorAll('[data-trouble]')) b.onclick = () => act(`/trouble/${b.dataset.trouble}`);
$('again').onclick = () => { note = ''; open(); };
document.addEventListener('visibilitychange', () => {
  hiddenSince = Date.now();
  if (!document.hidden && room && !ended) refresh();
});
buttons();
if (room) refresh(); else open();

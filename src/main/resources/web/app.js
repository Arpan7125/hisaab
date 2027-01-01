const $ = (id) => document.getElementById(id);
const WORDS = { sent: 'Message', done: 'Booked', again: 'Repeated', refused: 'Refused', stop: 'Crash', aside: 'Set aside' };
const rupees = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });

/** Some browsers refuse to keep anything. Then the books last until a reload. */
function keep(id) {
  try {
    if (id) sessionStorage.setItem('hisaab-room', id);
    return sessionStorage.getItem('hisaab-room');
  } catch {
    return null;
  }
}

let room = keep();
let state = null;
let turn = 0; // answers to older questions are ignored
let timer;
let sending = false;
let opening = false;
let failures = 0;
let seen = 0; // the newest line of the log that is on the page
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
}

async function ask(path, method = 'GET', body = undefined) {
  const slow = setTimeout(() => { $('slow').textContent = 'The server is slow to answer. One moment…'; }, 3000);
  try {
    const response = await fetch(`demo/rooms${path}`, { method, body: body && JSON.stringify(body), signal: AbortSignal.timeout(20_000) });
    const reply = await response.json().catch(() => null);
    failures = 0;
    if (!response.ok || !reply) throw Object.assign(new Error(reply?.error ?? 'The server did not answer properly.'), { status: response.status });
    return reply;
  } catch (error) {
    if (!error.status) failures++;
    throw error;
  } finally {
    clearTimeout(slow);
    $('slow').textContent = '';
  }
}

function later() {
  clearTimeout(timer);
  // A forgotten tab stops asking, so that its place goes to somebody else.
  if (ended || (document.hidden && Date.now() - hiddenSince > 5 * 60_000)) return;
  timer = setTimeout(() => (room ? refresh() : open()), !room ? 10_000 : state?.busy || failures ? Math.min(20_000, 250 * 2 ** failures) : 20_000);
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
  trouble('These books are closed. Press "Start with new books".');
}

async function open() {
  if (opening) return;
  opening = true;
  clearTimeout(timer);
  const mine = ++turn;
  const old = room;
  try {
    const reply = await ask(old ? `?instead=${encodeURIComponent(old)}` : '', 'POST');
    if (mine !== turn) return;
    room = reply.room;
    ended = false;
    keep(room);
    seen = 0;
    trouble();
    $('log').replaceChildren();
    state = null;
    draw(reply);
  } catch (error) {
    if (mine !== turn) return;
    const why = error.status ? error.message : 'The server cannot be reached.';
    trouble(`${why} ${old ? 'Try again in a moment.' : 'This page tries again by itself.'}`);
  } finally {
    opening = false;
  }
  later();
}

/** Does something that takes a moment, and follows it to the end. */
async function act(path, body) {
  if (!state || ended || sending || opening || state.busy) return;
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
  for (const id of ['check', 'still']) $(id).classList.toggle('wrong', !next.balanced);
  $('still').textContent = `Together ${rupees.format(next.total)}. ${$('check').textContent}`;
  log(next.log, Boolean(before));
  $('empty').hidden = next.log.length > 0;
  buttons();
}

/** Newest first. Only what is new is added, so that a screen reader reads each line once. */
function log(lines, animate) {
  for (const line of lines.filter((l) => l.n > seen)) {
    seen = line.n;
    $('log').prepend(make('li', { className: `${line.kind}${animate ? ' new' : ''}` }, make('b', {}, WORDS[line.kind]), make('span', {}, line.text)));
  }
  while ($('log').children.length > lines.length) $('log').lastChild.remove();
}

function wrong(text = '', field = null) {
  $('wrong').textContent = text;
  for (const id of ['to', 'amount']) $(id).setAttribute('aria-invalid', id === field);
  if (field) $(field).focus();
}

$('pay').oninput = () => wrong();
$('pay').onsubmit = (event) => {
  event.preventDefault();
  if (!state) return wrong('The books are not open yet.');
  const amount = $('amount').value.trim().replaceAll(',', '').replace(/^₹\s*/, '').replace(/(\.\d)$/, '$10');
  if ($('from').value === $('to').value) return wrong('Choose two different people.', 'to');
  if (!/^\d+(\.\d\d)?$/.test(amount)) return wrong('Write the amount like 120 or 120.50.', 'amount');
  wrong();
  return act('/payments', { from: $('from').value, to: $('to').value, amount: amount.replace(/^0+(?=\d)/, '') });
};
for (const b of document.querySelectorAll('[data-trouble]')) b.onclick = () => act(`/trouble/${b.dataset.trouble}`);
$('again').onclick = () => { note = ''; open(); };
document.addEventListener('visibilitychange', () => {
  hiddenSince = Date.now();
  if (document.hidden || ended || opening || sending) return;
  if (room) refresh(); else open();
});
buttons();
if (room) refresh(); else open();

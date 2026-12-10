'use strict';

/* ---------------------------------------------------------------- helpers */
const $ = (s, r = document) => r.querySelector(s);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const nf = (v, d = 2) => v == null || isNaN(v) ? '–' : Number(v).toLocaleString('en-IN', { minimumFractionDigits: d, maximumFractionDigits: d });
const int = v => v == null ? '–' : Number(v).toLocaleString('en-IN');
const cr = v => v == null ? '–' : nf(v / 1e7);
const pct = v => v == null || isNaN(v) ? '–' : (v > 0 ? '+' : '') + nf(v) + '%';
const sign = v => v > 0 ? 'pos' : v < 0 ? 'neg' : 'mut';
const badge = (text, color) => `<span class="badge b-${color}">${esc(text)}</span>`;

const state = { date: '', status: null, tab: 'picks', cache: {}, exitSel: 'REVERSAL' };

async function api(path, opts) {
  const r = await fetch('/api' + path, opts);
  if (r.status === 204) return null;
  if (!r.ok) {
    let msg = path + ' -> HTTP ' + r.status;
    try { const j = await r.json(); if (j.message) msg = j.message; } catch (e) { /* not json */ }
    throw new Error(msg);
  }
  return r.json();
}
const post = (path, body) => api(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: body == null ? undefined : JSON.stringify(body) });

// exit rule choice shared by Trade Setups, the stock pop-up and the strategy test
const EXIT_OPTIONS = [['REVERSAL', 'First reversal candle'], ['EMA-9-1', 'Close beyond EMA 9 (1-min)'], ['EMA-20-1', 'Close beyond EMA 20 (1-min)'],
  ['EMA-9-5', 'Close beyond EMA 9 (5-min)'], ['EMA-20-5', 'Close beyond EMA 20 (5-min)']];
const exitSelect = (id, v) => `<select id="${id}">${EXIT_OPTIONS.map(([k, l]) => `<option value="${k}"${k === v ? ' selected' : ''}>${l}</option>`).join('')}</select>`;
const exitLabelOf = sel => (EXIT_OPTIONS.find(o => o[0] === sel) || EXIT_OPTIONS[0])[1];
const exitParams = sel => { if (!sel || sel === 'REVERSAL') return 'exit=REVERSAL'; const p = sel.split('-'); return `exit=EMA&ema=${p[1]}&tf=${p[2]}`; };
const q = () => state.date ? '?date=' + encodeURIComponent(state.date) : '';
const qx = extra => q() + (extra ? (q() ? '&' : '?') + extra : '');

function toast(msg) {
  const t = $('#toast');
  t.textContent = msg;
  t.classList.remove('hidden');
  clearTimeout(toast.h);
  toast.h = setTimeout(() => t.classList.add('hidden'), 3500);
}

/* ---------------------------------------------------------------- generic sortable table */
const tables = {};
const col = (k, label, o = {}) => ({ k, label, ...o });
const numCol = (k, label, d = 2) => col(k, label, { f: r => nf(r[k], d) });
const pctCol = (k, label) => col(k, label, { f: r => `<span class="${sign(r[k])}">${pct(r[k])}</span>` });
const symCol = () => col('symbol', 'Symbol', { left: true, f: r => `<b>${esc(r.symbol)}</b>` });

function mountTable(id, el, cols, rows, o = {}) {
  const keep = tables[id];
  tables[id] = { el, cols, rows, sortK: keep?.sortK ?? o.sortK, desc: keep?.desc ?? (o.desc !== false), onRow: o.onRow, filter: keep?.filter ?? o.filter ?? null, shown: [] };
  drawTable(id);
}

function drawTable(id) {
  const t = tables[id];
  let rows = t.filter ? t.rows.filter(t.filter) : t.rows.slice();
  const c = t.cols.find(x => x.k === t.sortK);
  if (c) {
    const get = c.v || (r => r[c.k]);
    rows.sort((a, b) => {
      const x = get(a), y = get(b);
      if (x == null && y == null) return 0;
      if (x == null) return 1;
      if (y == null) return -1;
      const d = typeof x === 'string' ? x.localeCompare(y) : x - y;
      return t.desc ? -d : d;
    });
  }
  t.shown = rows;
  if (!rows.length) { t.el.innerHTML = '<div class="empty">No rows to show.</div>'; return; }
  const head = t.cols.map(x => `<th data-k="${x.k}" class="${x.left ? 'l ' : ''}${x.k === t.sortK ? 'sorted' + (t.desc ? ' desc' : '') : ''}">${esc(x.label)}</th>`).join('');
  const body = rows.map((r, i) => `<tr${t.onRow ? ' class="click"' : ''} data-i="${i}">` +
    t.cols.map(x => `<td class="${x.left ? 'l' : ''}">${x.f ? x.f(r) : esc(r[x.k] ?? '–')}</td>`).join('') + '</tr>').join('');
  t.el.innerHTML = `<div class="tablewrap"><table><thead><tr>${head}</tr></thead><tbody>${body}</tbody></table></div><p class="note">${rows.length} row(s)</p>`;
  t.el.querySelectorAll('th').forEach(th => th.onclick = () => {
    const k = th.dataset.k;
    if (t.sortK === k) t.desc = !t.desc; else { t.sortK = k; t.desc = true; }
    drawTable(id);
  });
  if (t.onRow) t.el.querySelectorAll('tbody tr').forEach(tr => tr.onclick = () => t.onRow(t.shown[+tr.dataset.i]));
}

function chips(el, options, initial, onChange) {
  let cur = initial;
  const draw = () => {
    el.innerHTML = options.map(([k, l]) => `<button class="chip${k === cur ? ' on' : ''}" data-k="${k}">${esc(l)}</button>`).join('');
    el.querySelectorAll('button').forEach(b => b.onclick = () => { cur = b.dataset.k; draw(); onChange(cur); });
  };
  draw();
}

/* ---------------------------------------------------------------- badges */
const VERDICTS = {
  STAYED_HIGH: ['Stayed High', 'green'], STAYED_LOW: ['Stayed Low', 'red'],
  REVERSED_DOWN: ['Reversed ↓', 'amber'], REVERSED_UP: ['Reversed ↑', 'amber'],
  CHOPPY: ['Choppy', 'grey'], NO_GAP: ['No gap', 'grey']
};
const verdictBadge = v => v ? badge(...VERDICTS[v] || [v, 'grey']) : '<span class="mut">–</span>';
const dirBadge = d => d === 'GREEN' ? badge('GREEN', 'green') : d === 'RED' ? badge('RED', 'red') : d ? badge(d, 'grey') : '–';
const biasBadge = b => b === 'LONG' ? badge('LONG', 'green') : b === 'SHORT' ? badge('SHORT', 'red') : badge('NEUTRAL', 'grey');
const statusBadge = s => s === 'TRIGGERED' ? badge('TRADE', 'blue') : s === 'WAITING' ? badge('WAITING', 'amber') : badge('NO TRADE', 'grey');
const exitBadge = r => ({ REVERSAL: badge('Reversal', 'amber'), EMA_EXIT: badge('EMA exit', 'amber'), STOP_LOSS: badge('Stop loss', 'red'), TARGET: badge('Target', 'green'), TIME_EXIT: badge('Time exit', 'blue'), OPEN: badge('Open', 'blue'), SQUARE_OFF: badge('Square-off', 'grey'), END_OF_DATA: badge('End of data', 'grey'), MANUAL: badge('Manual', 'grey') }[r] || '–');

/* ---------------------------------------------------------------- tabs / loading */
document.querySelectorAll('#tabs button').forEach(b => b.onclick = () => showTab(b.dataset.tab));
$('#modalClose').onclick = () => $('#modal').classList.add('hidden');
$('#modal').onclick = e => { if (e.target.id === 'modal') $('#modal').classList.add('hidden'); };
$('#dateSelect').onchange = e => { state.date = e.target.value; render(); };

function showTab(name) {
  state.tab = name;
  document.querySelectorAll('#tabs button').forEach(b => b.classList.toggle('active', b.dataset.tab === name));
  document.querySelectorAll('.tab').forEach(s => s.classList.toggle('active', s.id === 'tab-' + name));
  render();
}

const renderers = { picks: renderPicks, dashboard: renderDashboard, preopen: renderPreOpen, movers: renderMovers, setups: renderSetups, paper: renderPaper, auto: renderAuto, analysis: renderAnalysis, study: renderStudy, history: renderHistory };

async function render() {
  const el = $('#tab-' + state.tab);
  try {
    await renderers[state.tab](el);
  } catch (e) {
    el.innerHTML = `<div class="empty">Could not load data: ${esc(e.message)}</div>`;
  }
}

async function loadStatus() {
  state.status = await api('/status');
  const sel = $('#dateSelect');
  const dates = state.status.storedDates;
  if (!state.date || !dates.includes(state.date)) state.date = state.status.latestDate || '';
  sel.innerHTML = dates.map(d => `<option value="${d}"${d === state.date ? ' selected' : ''}>${d}</option>`).join('') || '<option value="">no data yet</option>';
}

/* ---------------------------------------------------------------- dashboard */
async function renderDashboard(el) {
  await loadStatus();
  const s = state.status;
  const [pre, setups, analysis, movers] = s.hasPreOpen
    ? await Promise.all([api('/preopen' + q()), api('/setups' + q()), api('/analysis' + q()), api('/movers' + q())])
    : [null, null, null, null];
  const rows = pre?.rows || [];
  const up = rows.filter(r => r.pChange > 0).length, down = rows.filter(r => r.pChange < 0).length;
  const st = setups?.stats;
  const slotChip = k => (movers && movers[k]) ? badge(k + ' ✓', 'green') : badge(k, 'grey');
  const top = (list, n) => list.slice(0, n).map(r => `<tr><td class="l"><b>${esc(r.symbol)}</b></td><td>${nf(r.iep)}</td><td class="${sign(r.pChange)}">${pct(r.pChange)}</td><td>${nf(r.imbalancePct, 1)}%</td></tr>`).join('');
  const gainers = [...rows].sort((a, b) => b.pChange - a.pChange).filter(r => r.pChange > 0);
  const losers = [...rows].sort((a, b) => a.pChange - b.pChange).filter(r => r.pChange < 0);
  el.innerHTML = `
    <div class="cards">
      <div class="card"><div class="k">Data for</div><div class="v">${esc(state.date || '–')}</div><div class="s">${esc(pre?.dataTime || 'nothing captured yet')}</div></div>
      <div class="card"><div class="k">Pre-open F&amp;O stocks</div><div class="v">${rows.length}</div><div class="s"><span class="pos">${up} up</span> · <span class="neg">${down} down</span> · ${rows.length - up - down} flat</div></div>
      <div class="card"><div class="k">Gainers / losers snapshots</div><div class="v" style="font-size:15px">${['T15', 'T30', 'EOD'].map(slotChip).join(' ')}</div><div class="s">+15 min · +30 min · end of day</div></div>
      <div class="card"><div class="k">1-minute series stored</div><div class="v">${s.intradayCount}</div><div class="s">F&amp;O stocks with intraday data</div></div>
      <div class="card"><div class="k">Trades from strategy</div><div class="v">${st ? st.triggered : 0}</div><div class="s">${st ? `${st.at0916} at 09:16 · ${st.at0920} at 09:20` : ''}</div></div>
      <div class="card"><div class="k">Win rate / avg P&amp;L</div><div class="v ${sign(st?.avgPnlPct)}">${st && st.triggered ? nf(st.winRatePct, 0) + '% / ' + pct(st.avgPnlPct) : '–'}</div><div class="s">closed trades only (futures price proxy)</div></div>
      <div class="card"><div class="k">Pre-open gainers that stayed high</div><div class="v pos">${analysis ? nf(analysis.gainersStayedHighPct, 0) + '%' : '–'}</div><div class="s">${analysis?.counts?.STAYED_HIGH || 0} stocks</div></div>
      <div class="card"><div class="k">Pre-open losers that stayed low</div><div class="v neg">${analysis ? nf(analysis.losersStayedLowPct, 0) + '%' : '–'}</div><div class="s">${analysis?.counts?.STAYED_LOW || 0} stocks</div></div>
    </div>

    <div class="panel">
      <h3>Capture data <small>runs automatically every trading morning while the app is running; use these to catch up</small></h3>
      <div class="toolbar">
        <button class="btn" data-cap="preopen">Read pre-open F&amp;O now</button>
        <button class="btn" data-cap="movers/T15">Gainers/Losers → +15 min</button>
        <button class="btn" data-cap="movers/T30">Gainers/Losers → +30 min</button>
        <button class="btn" data-cap="movers/EOD">Gainers/Losers → EOD</button>
        <button class="btn" data-cap="movers/LIVE">Gainers/Losers → live</button>
        <button class="btn alt" data-cap="intraday/shortlist">1-min data: shortlist</button>
        <button class="btn alt" data-cap="intraday/all">1-min data: all F&amp;O (~2 min)</button>
        ${s.hasPreOpen ? `<a class="btn alt" href="/api/preopen/csv${q()}">Download pre-open CSV</a>` : ''}
      </div>
    </div>

    <div class="grid2">
      <div class="panel"><h3>Top pre-open gainers <small>by indicative open price</small></h3>
        <table><thead><tr><th class="l">Symbol</th><th>IEP</th><th>%</th><th>Buy/Sell imbalance</th></tr></thead><tbody>${top(gainers, 8) || '<tr><td colspan="4" class="mut">no data</td></tr>'}</tbody></table></div>
      <div class="panel"><h3>Top pre-open losers</h3>
        <table><thead><tr><th class="l">Symbol</th><th>IEP</th><th>%</th><th>Buy/Sell imbalance</th></tr></thead><tbody>${top(losers, 8) || '<tr><td colspan="4" class="mut">no data</td></tr>'}</tbody></table></div>
    </div>

    <div class="grid2">
      <div class="panel"><h3>Strategy implemented</h3>
        <ol class="steps">
          <li><b>Bias</b> – pre-open gap: IEP above previous close = LONG, below = SHORT (gap ≥ 0.30%).</li>
          <li><b>09:16 trade</b> – first 1-minute candle (09:15) closes in the bias direction → enter at its close, stop at the candle extreme.</li>
          <li><b>Missed? 09:20 trade</b> – 09:15–09:19 block agrees with the bias, price holds the right side of IEP and closes in the top/bottom 35% of the range, last candle moving with the trade.</li>
          <li><b>Exit</b> – first candle that closes against the position (reversal), stop-loss hit, or 15:15 square-off.</li>
        </ol>
        <p class="note">Prices come from NSE's 1-minute equity series (cash price as a proxy for the stock future).</p></div>
      <div class="panel"><h3>Activity log</h3><div class="log">${esc((s.log || []).join('\n') || 'No captures yet in this session.')}</div></div>
    </div>`;
  el.querySelectorAll('[data-cap]').forEach(b => b.onclick = async () => {
    try {
      const r = await api('/capture/' + b.dataset.cap, { method: 'POST' });
      toast(r.message);
      [3000, 12000, 40000].forEach(ms => setTimeout(() => { if (state.tab === 'dashboard') render(); }, ms));
    } catch (e) { toast(e.message); }
  });
}

/* ---------------------------------------------------------------- pre-open */
async function renderPreOpen(el) {
  await loadStatus();
  const [pre, ranks, analysis] = await Promise.all([api('/preopen' + q()), api('/preopen/shortlist' + q()), api('/analysis' + q())]);
  if (!pre) { el.innerHTML = '<div class="empty">No pre-open data captured yet. Use “Read pre-open F&amp;O now” on the dashboard.</div>'; return; }
  const verdicts = Object.fromEntries((analysis?.rows || []).map(v => [v.symbol, v]));
  const rows = pre.rows.map(r => ({ ...r, rank: ranks[r.symbol] || 0, v: verdicts[r.symbol] }));
  el.innerHTML = `
    <div class="toolbar">
      <div class="chips" id="preChips"></div>
      <input type="search" id="preSearch" placeholder="Search symbol">
      <span class="spacer"></span>
      <span class="mut">Pre-open snapshot: ${esc(pre.dataTime)}</span>
      <a class="btn alt" href="/api/preopen/csv${q()}">Download CSV</a>
    </div>
    <div id="preTable"></div>
    <p class="note">Shortlist = top ${Object.keys(ranks).length / 2 | 0} gainers and losers by IEP change; their 1-minute data is polled every minute during 09:16–09:59. “Result” compares the pre-open signal with how the stock actually traded all day.</p>`;
  let mode = 'all', text = '';
  const apply = () => { tables.pre.filter = r => (text === '' || r.symbol.toLowerCase().includes(text)) &&
    (mode === 'all' || (mode === 'up' && r.pChange > 0) || (mode === 'down' && r.pChange < 0) || (mode === 'short' && r.rank > 0) ||
     (mode === 'high' && r.v?.verdict === 'STAYED_HIGH') || (mode === 'low' && r.v?.verdict === 'STAYED_LOW')); drawTable('pre'); };
  mountTable('pre', $('#preTable'), [
    symCol(), numCol('prevClose', 'Prev Close'), numCol('iep', 'IEP / Final Price'), numCol('change', 'Change'),
    pctCol('pChange', '% Change'), col('finalQty', 'Final Qty', { f: r => int(r.finalQty) }),
    col('turnover', 'Value (₹ Cr)', { f: r => cr(r.turnover) }), col('marketCap', 'FFM Cap (₹ Cr)', { f: r => cr(r.marketCap) }),
    numCol('yearHigh', '52W High'), numCol('yearLow', '52W Low'),
    col('totalBuyQty', 'Buy Qty', { f: r => int(r.totalBuyQty) }), col('totalSellQty', 'Sell Qty', { f: r => int(r.totalSellQty) }),
    col('imbalancePct', 'Imbalance', { f: r => `<span class="${sign(r.imbalancePct)}">${nf(r.imbalancePct, 1)}%</span>` }),
    col('rank', 'Shortlist', { f: r => r.rank ? badge('#' + r.rank + (r.pChange > 0 ? ' ▲' : ' ▼'), r.pChange > 0 ? 'green' : 'red') : '' }),
    col('verdict', 'Result of the day', { v: r => r.v?.dayPct ?? null, f: r => r.v ? `${verdictBadge(r.v.verdict)} <span class="${sign(r.v.dayPct)}">${pct(r.v.dayPct)}</span>` : '<span class="mut">–</span>' })
  ], rows, { sortK: 'pChange', onRow: r => openStock(r.symbol) });
  chips($('#preChips'), [['all', 'All'], ['up', 'Gainers'], ['down', 'Losers'], ['short', 'Shortlist'], ['high', 'Stayed high'], ['low', 'Stayed low']], 'all', m => { mode = m; apply(); });
  $('#preSearch').oninput = e => { text = e.target.value.trim().toLowerCase(); apply(); };
  apply();
}

/* ---------------------------------------------------------------- gainers / losers */
const SLOT_LABEL = { T15: 'After 15 minutes (≈09:30)', T30: 'After 30 minutes (≈09:45)', EOD: 'End of day', LIVE: 'Live snapshot' };

async function renderMovers(el) {
  await loadStatus();
  const [movers, pre] = await Promise.all([api('/movers' + q()), api('/preopen' + q())]);
  const slots = Object.keys(movers || {});
  if (!slots.length) { el.innerHTML = '<div class="empty">No gainers/losers snapshots yet. They are captured at 09:30, 09:45 and after market close, or use the dashboard buttons.</div>'; return; }
  const preMap = Object.fromEntries((pre?.rows || []).map(r => [r.symbol, r.pChange]));
  const cols = [col('rank', '#', { left: true }), symCol(), numCol('ltp', 'LTP'), pctCol('pChange', '% Change'), numCol('open', 'Open'), numCol('high', 'High'), numCol('low', 'Low'), numCol('prevClose', 'Prev Close'), col('volume', 'Volume (lakh)'), col('turnover', 'Turnover (₹ Cr)'), pctCol('nearWkHigh', 'vs 52W High'), pctCol('nearWkLow', 'vs 52W Low')];

  // symbol consistency across the captured slots
  const order = ['T15', 'T30', 'EOD'].filter(k => movers[k]);
  const cons = {};
  order.forEach(k => {
    movers[k].gainers.forEach(r => { (cons[r.symbol] ??= { symbol: r.symbol, g: 0, l: 0 })[k] = r.pChange; cons[r.symbol].g++; });
    movers[k].losers.forEach(r => { (cons[r.symbol] ??= { symbol: r.symbol, g: 0, l: 0 })[k] = r.pChange; cons[r.symbol].l++; });
  });
  const consRows = Object.values(cons).map(r => ({ ...r, pre: preMap[r.symbol], label: r.g >= 2 && !r.l ? 'Persistent gainer' : r.l >= 2 && !r.g ? 'Persistent loser' : r.g && r.l ? 'Flipped side' : 'Appeared once' }));

  el.innerHTML = `
    <div class="panel"><h3>Consistency across snapshots <small>F&amp;O stocks that appear in the top-20 lists</small></h3>
      <div class="chips" id="consChips" style="margin-bottom:10px"></div><div id="consTable"></div></div>
    ${slots.map(k => `<div class="panel"><h3>${esc(SLOT_LABEL[k] || k)} <small>NSE data time: ${esc(movers[k].dataTime)} · captured ${esc(movers[k].fetchedAt.replace('T', ' ').slice(0, 19))}</small></h3>
      <div class="grid2"><div><h3 class="pos">Top gainers (F&amp;O)</h3><div id="mv-${k}-g"></div></div><div><h3 class="neg">Top losers (F&amp;O)</h3><div id="mv-${k}-l"></div></div></div></div>`).join('')}`;
  slots.forEach(k => {
    mountTable('mv-' + k + '-g', $(`#mv-${k}-g`), cols, movers[k].gainers, { sortK: 'rank', desc: false, onRow: r => openStock(r.symbol) });
    mountTable('mv-' + k + '-l', $(`#mv-${k}-l`), cols, movers[k].losers, { sortK: 'rank', desc: false, onRow: r => openStock(r.symbol) });
  });
  const labelColor = l => ({ 'Persistent gainer': 'green', 'Persistent loser': 'red', 'Flipped side': 'amber' }[l] || 'grey');
  const slotCol = k => col(k, SLOT_LABEL[k].split(' (')[0], { f: r => r[k] == null ? '<span class="mut">–</span>' : `<span class="${sign(r[k])}">${pct(r[k])}</span>` });
  mountTable('cons', $('#consTable'), [symCol(), col('pre', 'Pre-open %', { f: r => r.pre == null ? '–' : `<span class="${sign(r.pre)}">${pct(r.pre)}</span>` }), ...order.map(slotCol),
    col('g', 'Gainer lists'), col('l', 'Loser lists'), col('label', 'Pattern', { left: true, f: r => badge(r.label, labelColor(r.label)) })],
    consRows, { sortK: 'g', onRow: r => openStock(r.symbol) });
  chips($('#consChips'), [['all', 'All'], ['Persistent gainer', 'Persistent gainers'], ['Persistent loser', 'Persistent losers'], ['Flipped side', 'Flipped']], 'all', m => { tables.cons.filter = m === 'all' ? null : r => r.label === m; drawTable('cons'); });
}

/* ---------------------------------------------------------------- trade setups */
async function renderSetups(el) {
  await loadStatus();
  const rep = await api('/setups' + qx(exitParams(state.exitSel)));
  if (!rep || !rep.setups.length) { el.innerHTML = '<div class="empty">No 1-minute data stored for this day yet. Use “1-min data” buttons on the dashboard (shortlist is polled automatically after 09:16).</div>'; return; }
  const s = rep.stats;
  el.innerHTML = `
    <div class="cards">
      <div class="card"><div class="k">Evaluated</div><div class="v">${s.evaluated}</div></div>
      <div class="card"><div class="k">Trades</div><div class="v">${s.triggered}</div><div class="s">${s.at0916} at 09:16 · ${s.at0920} at 09:20</div></div>
      <div class="card"><div class="k">Winners / Losers</div><div class="v"><span class="pos">${s.wins}</span> / <span class="neg">${s.losses}</span></div><div class="s">${s.open} still open</div></div>
      <div class="card"><div class="k">Win rate</div><div class="v">${nf(s.winRatePct, 0)}%</div></div>
      <div class="card"><div class="k">Avg P&amp;L per trade</div><div class="v ${sign(s.avgPnlPct)}">${pct(s.avgPnlPct)}</div></div>
      <div class="card"><div class="k">Sum of P&amp;L %</div><div class="v ${sign(s.totalPnlPct)}">${pct(s.totalPnlPct)}</div></div>
    </div>
    <div class="toolbar"><div class="chips" id="setChips"></div><span class="spacer"></span>
      <label class="mut">Exit rule ${exitSelect('setExit', state.exitSel)}</label>
      <span class="mut">Entry = close of the signal candle · Exit = ${esc(exitLabelOf(state.exitSel))}, stop or 15:15 · % on price</span></div>
    <div id="setTable"></div>`;
  mountTable('set', $('#setTable'), [
    symCol(), col('rank', 'Shortlist', { f: r => r.rank ? badge('#' + r.rank, 'blue') : '' }), col('bias', 'Bias', { left: true, f: r => biasBadge(r.bias) }),
    col('preOpenPct', 'Pre-open %', { v: r => Math.abs(r.preOpenPct), f: r => `<span class="${sign(r.preOpenPct)}">${pct(r.preOpenPct)}</span>` }),
    col('imbalancePct', 'Imbalance', { f: r => nf(r.imbalancePct, 1) + '%' }),
    col('firstCandleDir', '09:15 candle', { f: r => dirBadge(r.firstCandleDir) }),
    col('status', 'Status', { left: true, f: r => statusBadge(r.status) }), col('slot', 'Entry slot', { f: r => r.slot === 'NONE' ? '–' : r.slot }),
    col('side', 'Side', { f: r => r.side === 'BUY' ? badge('BUY', 'green') : r.side === 'SELL' ? badge('SELL', 'red') : '–' }),
    numCol('entryPrice', 'Entry'), numCol('stopPrice', 'Stop'), numCol('riskPct', 'Risk %'),
    col('exitTime', 'Exit time', { f: r => r.exitTime || '–' }), numCol('exitPrice', 'Exit / Mark'), col('exitReason', 'Exit reason', { f: r => exitBadge(r.exitReason) }),
    pctCol('pnlPct', 'P&L %'), pctCol('maxRunUpPct', 'Max run-up'), numCol('maxDrawdownPct', 'Max drawdown %'),
    col('reason', 'Note', { left: true, f: r => `<span class="mut">${esc(r.status === 'TRIGGERED' ? '' : r.reason)}</span>` })
  ], rep.setups, { sortK: 'preOpenPct', onRow: r => openStock(r.symbol) });
  let mode = 'trade';
  const apply = () => { tables.set.filter = r => mode === 'all' || (mode === 'trade' && r.status === 'TRIGGERED') || (mode === 'short' && r.rank > 0) ||
    (mode === 'a' && r.slot === '09:16') || (mode === 'b' && r.slot === '09:20') || (mode === 'none' && r.status !== 'TRIGGERED' && r.bias !== 'NEUTRAL'); drawTable('set'); };
  chips($('#setChips'), [['trade', 'Trades'], ['a', '09:16 entries'], ['b', '09:20 entries'], ['short', 'Shortlist'], ['none', 'Gap but no trade'], ['all', 'All']], 'trade', m => { mode = m; apply(); });
  $('#setExit').onchange = e => { state.exitSel = e.target.value; render(); };
  apply();
}

/* ---------------------------------------------------------------- stayed high / low */
async function renderAnalysis(el) {
  await loadStatus();
  const rep = await api('/analysis' + q());
  if (!rep || !rep.rows.length) { el.innerHTML = '<div class="empty">Needs pre-open data plus 1-minute data for the day (dashboard → “1-min data: all F&amp;O”).</div>'; return; }
  const c = rep.counts;
  el.innerHTML = `
    <div class="cards">
      <div class="card"><div class="k">Pre-open gainers that stayed high</div><div class="v pos">${nf(rep.gainersStayedHighPct, 0)}%</div><div class="s">${c.STAYED_HIGH || 0} stocks · ${c.REVERSED_DOWN || 0} reversed down</div></div>
      <div class="card"><div class="k">Pre-open losers that stayed low</div><div class="v neg">${nf(rep.losersStayedLowPct, 0)}%</div><div class="s">${c.STAYED_LOW || 0} stocks · ${c.REVERSED_UP || 0} reversed up</div></div>
      <div class="card"><div class="k">Choppy</div><div class="v">${c.CHOPPY || 0}</div><div class="s">gap faded but did not reverse</div></div>
      <div class="card"><div class="k">No gap (&lt; 0.30%)</div><div class="v">${c.NO_GAP || 0}</div></div>
    </div>
    <div class="toolbar"><div class="chips" id="anChips"></div><span class="spacer"></span>
      <span class="mut">Stayed high/low = ≥ 80% of the day's 1-minute closes on the gap side of yesterday's close and the day closed there</span></div>
    <div id="anTable"></div>`;
  mountTable('an', $('#anTable'), [
    symCol(), col('bucket', 'Pre-open', { left: true, f: r => r.bucket === 'GAINER' ? badge('GAINER', 'green') : r.bucket === 'LOSER' ? badge('LOSER', 'red') : badge('FLAT', 'grey') }),
    col('preOpenPct', 'Pre-open %', { v: r => Math.abs(r.preOpenPct), f: r => `<span class="${sign(r.preOpenPct)}">${pct(r.preOpenPct)}</span>` }),
    numCol('prevClose', 'Prev Close'), numCol('iep', 'IEP'), numCol('open', 'Open'),
    col('high', 'Day High', { f: r => `${nf(r.high)} <span class="mut">${esc(r.highTime)}</span>` }), col('low', 'Day Low', { f: r => `${nf(r.low)} <span class="mut">${esc(r.lowTime)}</span>` }),
    numCol('close', 'Close'), pctCol('dayPct', 'Day % vs prev'), pctCol('closeVsIepPct', 'Close vs IEP'),
    col('pctMinutesAbovePrev', '% mins above prev', { f: r => nf(r.pctMinutesAbovePrev, 0) + '%' }), col('pctMinutesBelowPrev', '% mins below prev', { f: r => nf(r.pctMinutesBelowPrev, 0) + '%' }),
    col('firstCandleDir', '09:15 candle', { f: r => dirBadge(r.firstCandleDir) }), col('firstCandleAgrees', 'Candle agrees', { f: r => r.bucket === 'FLAT' ? '–' : r.firstCandleAgrees ? badge('yes', 'green') : badge('no', 'amber') }),
    col('verdict', 'Verdict', { left: true, f: r => verdictBadge(r.verdict) }),
    col('tradeSlot', 'Trade', { f: r => r.tradeSlot || '–' }), pctCol('tradePnlPct', 'Trade P&L')
  ], rep.rows, { sortK: 'preOpenPct', onRow: r => openStock(r.symbol) });
  let mode = 'all';
  const apply = () => { tables.an.filter = r => mode === 'all' || r.verdict === mode || (mode === 'gain' && r.bucket === 'GAINER') || (mode === 'lose' && r.bucket === 'LOSER') ||
    (mode === 'REV' && r.verdict.startsWith('REVERSED')); drawTable('an'); };
  chips($('#anChips'), [['all', 'All'], ['gain', 'Gainers'], ['lose', 'Losers'], ['STAYED_HIGH', 'Stayed high'], ['STAYED_LOW', 'Stayed low'], ['REV', 'Reversed'], ['CHOPPY', 'Choppy']], 'all', m => { mode = m; apply(); });
  apply();
}

/* ---------------------------------------------------------------- history */
async function renderHistory(el) {
  const rows = await api('/leaderboard');
  if (!rows || !rows.length) { el.innerHTML = '<div class="empty">History builds up day by day once pre-open and 1-minute data are stored.</div>'; return; }
  el.innerHTML = `<div class="panel"><h3>Reliability of the pre-open signal, per stock <small>over all stored days</small></h3>
    <p class="note" style="margin-bottom:10px">Sustain score = share of pre-open gainer/loser days where the stock stayed on its pre-open side for the whole day. Stocks with a high score and several days of history are the best candidates for the 09:16 / 09:20 entry.</p><div id="hisTable"></div></div>`;
  mountTable('his', $('#hisTable'), [symCol(), col('days', 'Days seen'), col('gainerDays', 'Gainer days'), col('stayedHighDays', 'Stayed high'), col('loserDays', 'Loser days'), col('stayedLowDays', 'Stayed low'),
    col('sustainScore', 'Sustain score', { f: r => `<b class="${r.sustainScore >= 60 ? 'pos' : r.sustainScore <= 30 ? 'neg' : ''}">${nf(r.sustainScore, 0)}%</b>` }),
    col('trades', 'Strategy trades'), col('wins', 'Wins'), pctCol('avgTradePnlPct', 'Avg trade P&L')], rows, { sortK: 'sustainScore', onRow: r => openStock(r.symbol) });
}

/* ---------------------------------------------------------------- stock detail modal */
const modalState = { d: null, e9: true, e20: true, tf: 1 };

function emaSeries(candles, period, tf) {
  const a = 2 / (period + 1);
  let ema = null;
  const out = [];
  candles.forEach((c, i) => {
    const [h, m] = c.time.split(':');
    const off = +h * 60 + +m - 555;
    if (tf <= 1 || (((off % tf) + tf) % tf) === tf - 1) { ema = ema === null ? c.close : a * c.close + (1 - a) * ema; out.push({ i, v: ema }); }
  });
  return out;
}

function emaLines() {
  const d = modalState.d, tf = modalState.tf, out = [];
  if (modalState.e9) out.push({ pts: emaSeries(d.candles, 9, tf), color: '#f2b441', label: `EMA 9 (${tf}-min)` });
  if (modalState.e20) out.push({ pts: emaSeries(d.candles, 20, tf), color: '#c07bff', label: `EMA 20 (${tf}-min)` });
  return out;
}

function drawCharts() {
  const lines = emaLines();
  $('#mLine').innerHTML = lineChart(modalState.d, lines);
  $('#mCandle').innerHTML = candleChart(modalState.d, lines);
}

async function openStock(symbol) {
  const d = await api('/stock/' + encodeURIComponent(symbol) + qx(exitParams(state.exitSel)));
  const box = $('#modalContent');
  $('#modal').classList.remove('hidden');
  if (!d) { box.innerHTML = `<h2>${esc(symbol)}</h2><div class="empty">No 1-minute data stored for this stock and day.</div>`; return; }
  const p = d.preOpen, s = d.setup;
  modalState.d = d;
  box.innerHTML = `
    <h2 style="margin:0 0 4px">${esc(d.symbol)} <small class="mut">${esc(d.date)}</small></h2>
    <div class="toolbar">${p ? `Prev close <b>${nf(p.prevClose)}</b> · IEP <b>${nf(p.iep)}</b> <span class="${sign(p.pChange)}">${pct(p.pChange)}</span> · Buy/Sell imbalance <b class="${sign(p.imbalancePct)}">${nf(p.imbalancePct, 1)}%</b>` : ''}
      ${s ? ` · ${biasBadge(s.bias)} ${statusBadge(s.status)} ${s.status === 'TRIGGERED' ? `${s.side} @ ${nf(s.entryPrice)} (${esc(s.slot)}) stop ${nf(s.stopPrice)} → ${exitBadge(s.exitReason)} ${nf(s.exitPrice)} <b class="${sign(s.pnlPct)}">${pct(s.pnlPct)}</b> <span class="mut">(exit rule: ${esc(exitLabelOf(state.exitSel))})</span>` : `<span class="mut">${esc(s.reason)}</span>`}` : ''}</div>
    <div class="toolbar"><b>Chart lines:</b>
      <label><input type="checkbox" id="mE9"${modalState.e9 ? ' checked' : ''}> <span style="color:#f2b441">EMA 9</span></label>
      <label><input type="checkbox" id="mE20"${modalState.e20 ? ' checked' : ''}> <span style="color:#c07bff">EMA 20</span></label>
      <label class="mut">Candles <select id="mTf"><option value="1"${modalState.tf === 1 ? ' selected' : ''}>1-minute</option><option value="5"${modalState.tf === 5 ? ' selected' : ''}>5-minute</option></select></label>
      <span class="mut">EMA is seeded from the first candle, so the first 10-20 minutes are rough.</span></div>
    <h3>Full day (1-minute prices)</h3><div id="mLine"></div>
    <h3>First 30 minutes (1-minute candles)</h3><div id="mCandle"></div>
    <div class="tablewrap" style="max-height:260px"><table><thead><tr><th class="l">Candle</th><th>Open</th><th>High</th><th>Low</th><th>Close</th><th>Colour</th></tr></thead><tbody>
    ${d.candles.slice(0, 20).map(c => `<tr><td class="l">${c.time}</td><td>${nf(c.open)}</td><td>${nf(c.high)}</td><td>${nf(c.low)}</td><td>${nf(c.close)}</td><td>${dirBadge(c.close > c.open ? 'GREEN' : c.close < c.open ? 'RED' : 'DOJI')}</td></tr>`).join('')}</tbody></table></div>
    <p class="note">NSE publishes about one price per minute, so candle open = previous close and high/low come from the prints inside the minute.</p>`;
  $('#mE9').onchange = e => { modalState.e9 = e.target.checked; drawCharts(); };
  $('#mE20').onchange = e => { modalState.e20 = e.target.checked; drawCharts(); };
  $('#mTf').onchange = e => { modalState.tf = +e.target.value; drawCharts(); };
  drawCharts();
}

const minuteOf = t => { const h = +t.slice(11, 13), m = +t.slice(14, 16); return h * 60 + m; };

const candleEndMinute = c => { const [h, m] = c.time.split(':'); return +h * 60 + +m + 1; };
const legendSvg = (lines, x, y) => lines.map((l, i) => `<text x="${x}" y="${y + i * 14}" fill="${l.color}" font-size="11">${l.label}</text>`).join('');

function lineChart(d, lines = []) {
  const pts = d.points.filter(x => x.phase === 'N');
  if (!pts.length) return '<div class="empty">No normal-session prices.</div>';
  const W = 1000, H = 280, L = 56, R = 14, T = 14, B = 26;
  const x0 = 555, x1 = 930;
  const ys = pts.map(x => x.price);
  if (d.preOpen) ys.push(d.preOpen.prevClose, d.preOpen.iep);
  lines.forEach(l => l.pts.forEach(p => ys.push(p.v)));
  let lo = Math.min(...ys), hi = Math.max(...ys);
  const pad = (hi - lo) * 0.06 || 1; lo -= pad; hi += pad;
  const X = m => L + (m - x0) / (x1 - x0) * (W - L - R), Y = v => T + (hi - v) / (hi - lo) * (H - T - B);
  const path = pts.map((x, i) => (i ? 'L' : 'M') + X(minuteOf(x.time)).toFixed(1) + ' ' + Y(x.price).toFixed(1)).join(' ');
  const emaPaths = lines.map(l => `<path d="${l.pts.map((p, i) => (i ? 'L' : 'M') + X(candleEndMinute(d.candles[p.i])).toFixed(1) + ' ' + Y(p.v).toFixed(1)).join(' ')}" fill="none" stroke="${l.color}" stroke-width="1.6"/>`).join('');
  let g = '';
  for (let i = 0; i <= 4; i++) { const v = lo + (hi - lo) * i / 4; g += `<line x1="${L}" x2="${W - R}" y1="${Y(v)}" y2="${Y(v)}" stroke="#222c39"/><text x="${L - 6}" y="${Y(v) + 4}" fill="#8b98a8" font-size="11" text-anchor="end">${nf(v)}</text>`; }
  for (let m = 555; m <= 930; m += 60) g += `<text x="${X(m)}" y="${H - 8}" fill="#8b98a8" font-size="11" text-anchor="middle">${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}</text>`;
  const ref = (v, color, label) => v ? `<line x1="${L}" x2="${W - R}" y1="${Y(v)}" y2="${Y(v)}" stroke="${color}" stroke-dasharray="5 4"/><text x="${W - R - 4}" y="${Y(v) - 4}" fill="${color}" font-size="11" text-anchor="end">${label} ${nf(v)}</text>` : '';
  const s = d.setup;
  let marks = '';
  if (s && s.status === 'TRIGGERED') {
    marks += `<circle cx="${X(minuteOf('2000-01-01T' + s.slot + ':00'))}" cy="${Y(s.entryPrice)}" r="5" fill="#4aa3ff"/>`;
    if (s.exitTime && s.exitReason !== 'OPEN') marks += `<circle cx="${X(minuteOf('2000-01-01T' + s.exitTime + ':00'))}" cy="${Y(s.exitPrice)}" r="5" fill="${s.pnlPct >= 0 ? '#21c17a' : '#f0544f'}"/>`;
  }
  return `<svg class="chart" viewBox="0 0 ${W} ${H}">${g}${ref(d.preOpen?.prevClose, '#f2b441', 'Prev close')}${ref(d.preOpen?.iep, '#4aa3ff', 'IEP')}  <path d="${path}" fill="none" stroke="#dfe6ee" stroke-width="1.5"/>${emaPaths}${marks}${legendSvg(lines, L + 8, T + 12)}</svg>`;
}

  function candleChart(d, lines = []) {
  const cs = d.candles.slice(0, 30);
  if (!cs.length) return '<div class="empty">No candles.</div>';
  const W = 1000, H = 300, L = 56, R = 14, T = 14, B = 26;
  const s = d.setup;
  const vals = cs.flatMap(c => [c.high, c.low]);
  if (s?.status === 'TRIGGERED') vals.push(s.stopPrice, s.entryPrice);
    lines.forEach(l => l.pts.filter(p => p.i < 30).forEach(p => vals.push(p.v)));
  let lo = Math.min(...vals), hi = Math.max(...vals);
  const pad = (hi - lo) * 0.08 || 1; lo -= pad; hi += pad;
  const slot = (W - L - R) / 30, Y = v => T + (hi - v) / (hi - lo) * (H - T - B);
  let g = '';
  for (let i = 0; i <= 4; i++) { const v = lo + (hi - lo) * i / 4; g += `<line x1="${L}" x2="${W - R}" y1="${Y(v)}" y2="${Y(v)}" stroke="#222c39"/><text x="${L - 6}" y="${Y(v) + 4}" fill="#8b98a8" font-size="11" text-anchor="end">${nf(v)}</text>`; }
  const body = cs.map((c, i) => {
    const x = L + i * slot + slot / 2, up = c.close >= c.open, color = up ? '#21c17a' : '#f0544f';
    const top = Y(Math.max(c.open, c.close)), h = Math.max(1.5, Math.abs(Y(c.open) - Y(c.close)));
    return `<line x1="${x}" x2="${x}" y1="${Y(c.high)}" y2="${Y(c.low)}" stroke="${color}"/><rect x="${x - slot * 0.3}" y="${top}" width="${slot * 0.6}" height="${h}" fill="${color}"/>` +
      (i % 3 === 0 ? `<text x="${x}" y="${H - 8}" fill="#8b98a8" font-size="10" text-anchor="middle">${c.time}</text>` : '');
  }).join('');
  const hl = (v, color, label) => `<line x1="${L}" x2="${W - R}" y1="${Y(v)}" y2="${Y(v)}" stroke="${color}" stroke-dasharray="5 4"/><text x="${W - R - 4}" y="${Y(v) - 4}" fill="${color}" font-size="11" text-anchor="end">${label} ${nf(v)}</text>`;
  const lines2 = s?.status === 'TRIGGERED' ? hl(s.entryPrice, '#4aa3ff', 'Entry') + hl(s.stopPrice, '#f0544f', 'Stop') : '';
  const emaPaths = lines.map(l => `<path d="${l.pts.filter(p => p.i < 30).map((p, k) => (k ? 'L' : 'M') + (L + p.i * slot + slot / 2).toFixed(1) + ' ' + Y(p.v).toFixed(1)).join(' ')}" fill="none" stroke="${l.color}" stroke-width="1.8"/>`).join('');
  return `<svg class="chart" viewBox="0 0 ${W} ${H}">${g}${body}${emaPaths}${lines2}${legendSvg(lines, L + 8, T + 12)}</svg>`;
}

/* ---------------------------------------------------------------- today's picks */
const instBadge = (inst, side) => inst === 'CALL' ? badge('BUY CALL', 'green') : badge('BUY PUT', 'red');
const scoreCell = s => `<span class="score" style="background:${s >= 70 ? '#1d6f4d' : s >= 50 ? '#2b3a4f' : '#4a3a2a'}">${nf(s, 0)}</span>`;

function paperFrom(symbol, instrument, entryTime) {
  state.paperPrefill = { symbol, instrument, entryTime };
  showTab('paper');
}
window.paperFrom = paperFrom;

async function renderPicks(el) {
  await loadStatus();
  const r = await api('/picks' + q());
  if (!r || !r.stages.length) { el.innerHTML = '<div class="empty">No pre-open data yet. Start the application before 09:05 IST (or use the Dashboard capture buttons).</div>'; return; }
  let latest = null;
  r.stages.forEach(s => { if (s.available) latest = s; });
  const chipList = list => list.length ? list.map(p => `<b>${esc(p.symbol)}</b> <span class="mut">${nf(p.score, 0)}</span>`).join(' · ') : '<span class="mut">none</span>';
  el.innerHTML = `
    <div class="panel"><h3>How to use this page in 4 steps</h3>
      <ol class="steps">
        <li><b>09:10-09:14</b> - read the <i>Pre-open view</i>. Note 2-3 stocks with a high score whose order imbalance supports the gap. Don't buy anything yet.</li>
        <li><b>09:16</b> - open <i>After the 09:15 candle</i>. If one of your stocks is listed, the first candle agrees with the gap: this is your 09:16 trade (LONG = buy CALL, SHORT = buy PUT).</li>
        <li><b>09:20</b> - if you missed it, open <i>After the 09:19 candle</i>. "ENTER at 09:20" = fresh entry; "RUNNING since 09:16" = already valid, don't chase if the price has run more than about 1R.</li>
        <li><b>Before ordering</b> - check the option's bid/ask spread in your broker app, size the lot to your risk using the Stop, and exit on the first candle that closes against you, at the stop, or by 15:15.</li></ol></div>
    <div class="panel">
      <div class="stagehead"><h3 style="margin:0">Best right now</h3>${latest ? badge(latest.stage === 'PRE' ? 'pre-open view' : latest.stage === 'C1' ? 'after 09:15 candle' : 'after 09:19 candle', 'blue') : ''}
        <small class="mut">${esc(r.date)} · pre-open data ${esc(r.dataTime)} ${r.live ? '· live, refreshes every 15 s' : ''}</small></div>
      <p style="margin:10px 0 4px"><span class="pos"><b>LONG (buy CALL):</b></span> ${latest ? chipList(latest.longs) : ''}</p>
      <p style="margin:4px 0"><span class="neg"><b>SHORT (buy PUT):</b></span> ${latest ? chipList(latest.shorts) : ''}</p>
      <p class="note">Score 0-100 = gap size + pre-open buy/sell imbalance + liquidity + the stock's own history (+ candle confirmation after 09:16 / 09:20). Rule-based, no AI. Click a row for charts; “Paper” sends it to the test model.</p>
    </div>
    ${r.stages.map(s => `<div class="panel"><div class="stagehead"><h3 style="margin:0">${esc(s.title)}</h3>${s === latest ? badge('LATEST', 'green') : ''}<small class="mut">${esc(s.asOf)}</small></div>
      <p class="note" style="margin:4px 0 10px">${esc(s.note)}</p>
      ${s.available ? `<div><h3 class="pos">LONG - buy CALL</h3><div id="pk-${s.stage}-L"></div><h3 class="neg" style="margin-top:14px">SHORT - buy PUT</h3><div id="pk-${s.stage}-S"></div></div>` : '<div class="empty" style="padding:14px">Not available yet.</div>'}</div>`).join('')}`;
  const cols = stage => [
    col('rank', '#', { left: true }), symCol(),
    col('action', 'Action', { left: true, v: r => r.score, f: r => `${instBadge(r.instrument)}<div class="mut" style="font-size:11px;white-space:normal;max-width:210px">${esc(r.action)}</div>` }),
    col('score', 'Score', { f: r => scoreCell(r.score) }),
    pctCol('gapPct', 'Pre-open gap'),
    ...(stage === 'PRE' ? [numCol('iep', 'IEP')] : [numCol('entry', 'Entry'), numCol('stop', 'Stop'), numCol('target', 'Target'), numCol('riskPct', 'Risk %'), pctCol('movePct', 'Since entry')]),
    col('probPct', 'History prob.', { f: r => r.probPct == null ? '–' : `${nf(r.probPct, 0)}% <span class="mut">(${r.histDays}d)</span>` }),
    col('imbalancePct', 'Imbalance', { f: r => `<span class="${sign(r.imbalancePct)}">${nf(r.imbalancePct, 0)}%</span>` }),
    col('reasons', 'Why', { left: true, f: r => `<div class="reasons">${r.reasons.map(x => `<div>• ${esc(x)}</div>`).join('')}</div>` }),
    col('paper', '', { f: r => `<button class="btn alt" onclick="event.stopPropagation();paperFrom('${esc(r.symbol)}','${r.instrument}','${r.slot === '09:20' ? '09:20' : '09:16'}')">Paper ▶</button>` })
  ];
  r.stages.filter(s => s.available).forEach(s => {
    mountTable(`pk-${s.stage}-L`, $(`#pk-${s.stage}-L`), cols(s.stage), s.longs, { sortK: 'rank', desc: false, onRow: x => openStock(x.symbol) });
    mountTable(`pk-${s.stage}-S`, $(`#pk-${s.stage}-S`), cols(s.stage), s.shorts, { sortK: 'rank', desc: false, onRow: x => openStock(x.symbol) });
  });
}

/* ---------------------------------------------------------------- paper trading */
const rs = v => v == null || isNaN(v) ? '–' : (v > 0 ? '+' : v < 0 ? '-' : '') + '₹' + Math.abs(v).toLocaleString('en-IN', { maximumFractionDigits: 0 });
const rsc = v => `<span class="${sign(v)}">${rs(v)}</span>`;
const inr = v => '₹' + Math.abs(v).toLocaleString('en-IN', { maximumFractionDigits: 0 });

function lineSvg(vals, labels, color, marks) {
  const W = 1000, H = 170, L = 56, R = 14, T = 12, B = 22;
  let lo = Math.min(...vals), hi = Math.max(...vals);
  const pad = (hi - lo) * 0.1 || 1; lo -= pad; hi += pad;
  const X = i => L + (vals.length < 2 ? 0 : i / (vals.length - 1)) * (W - L - R), Y = v => T + (hi - v) / (hi - lo) * (H - T - B);
  let g = '';
  for (let i = 0; i <= 3; i++) { const v = lo + (hi - lo) * i / 3; g += `<line x1="${L}" x2="${W - R}" y1="${Y(v)}" y2="${Y(v)}" stroke="#222c39"/><text x="${L - 6}" y="${Y(v) + 4}" fill="#8b98a8" font-size="11" text-anchor="end">${nf(v)}</text>`; }
  const step = Math.max(1, Math.ceil(vals.length / 8));
  labels.forEach((l, i) => { if (i % step === 0 || i === labels.length - 1) g += `<text x="${X(i)}" y="${H - 6}" fill="#8b98a8" font-size="10" text-anchor="middle">${l}</text>`; });
  const path = vals.map((v, i) => (i ? 'L' : 'M') + X(i).toFixed(1) + ' ' + Y(v).toFixed(1)).join(' ');
  const dots = (marks || []).map(m => `<circle cx="${X(m.i)}" cy="${Y(vals[m.i])}" r="5" fill="${m.c}"/>`).join('');
  return `<svg class="chart" viewBox="0 0 ${W} ${H}">${g}<path d="${path}" fill="none" stroke="${color}" stroke-width="2"/>${dots}</svg>`;
}

function simResultHtml(r) {
  const last = r.steps.length - 1;
  const marks = [{ i: 0, c: '#4aa3ff' }, ...(last > 0 ? [{ i: last, c: r.pnlRs >= 0 ? '#21c17a' : '#f0544f' }] : [])];
  const labels = r.steps.map(s => s.time);
  return `
    <div class="cards">
      <div class="card"><div class="k">${esc(r.action)} ${esc(r.instrument)} ${esc(r.symbol)}</div><div class="v" style="font-size:17px">${nf(r.strike, 2)} · ${esc(r.expiry)}</div><div class="s">${r.lots} lot × ${r.lotSize} · IV ${nf(r.ivPct, 1)}% · delta ${nf(r.entryDelta)}</div></div>
      <div class="card"><div class="k">Entry ${esc(r.entryTime)}</div><div class="v">${nf(r.entryPremium)}</div><div class="s">spot ${nf(r.entrySpot)} · capital ${inr(r.capitalRs)}</div></div>
      <div class="card"><div class="k">Exit ${esc(r.exitTime)} · ${esc(r.exitReason)}</div><div class="v">${nf(r.exitPremium)}</div><div class="s">spot ${nf(r.exitSpot)}</div></div>
      <div class="card"><div class="k">P&amp;L</div><div class="v ${sign(r.pnlRs)}">${rs(r.pnlRs)}</div><div class="s">${pct(r.pnlPct)} on premium</div></div>
      <div class="card"><div class="k">Best / worst while open</div><div class="v" style="font-size:17px"><span class="pos">${rs(r.maxProfitRs)}</span> / <span class="neg">${rs(r.maxLossRs)}</span></div><div class="s">from candle highs/lows</div></div>
    </div>
    <h3>Option premium</h3>${lineSvg(r.steps.map(s => s.premium), labels, '#f2b441', marks)}
    <h3>Stock price</h3>${lineSvg(r.steps.map(s => s.spot), labels, '#dfe6ee', marks)}
    ${r.savedId ? `<p class="pos">Saved to journal as #${r.savedId}.</p>` : ''}
    <p class="note">${r.notes.map(esc).join(' ')}</p>`;
}

async function renderPaper(el) {
  await loadStatus();
  const syms = await api('/paper/symbols') || [];
  const pf = state.paperPrefill || {};
  state.paperPrefill = null;
  const dates = state.status.storedDates;
  const inp = (id, label, v, type = 'text', extra = '') => `<label>${label}<input id="${id}" type="${type}" value="${esc(v ?? '')}" ${extra}></label>`;
  const sel = (id, label, opts, v) => `<label>${label}<select id="${id}">${opts.map(o => `<option${o === v ? ' selected' : ''}>${o}</option>`).join('')}</select></label>`;
  el.innerHTML = `
    <div class="panel"><h3>1. Replay a trade on a past day <small>premium = Black-Scholes estimate on the stored 1-minute prices</small></h3>
      <datalist id="symList">${syms.map(s => `<option value="${esc(s)}">`).join('')}</datalist>
      <div class="form">
        ${sel('pDate', 'Day', dates, state.date)}
        <label>Stock<input id="pSym" list="symList" value="${esc(pf.symbol || '')}" placeholder="e.g. RELIANCE"></label>
        ${sel('pInst', 'Option', ['CALL', 'PUT'], pf.instrument || 'CALL')}
        ${sel('pAct', 'Action', ['BUY', 'SELL'], 'BUY')}
        ${inp('pLots', 'Lots', 1, 'number', 'min="1"')}
        ${inp('pEntry', 'Entry time (candle close)', pf.entryTime || '09:16')}
        ${sel('pMode', 'Exit rule', ['REVERSAL', 'EMA', 'FIXED_TIME', 'SQUARE_OFF'], 'REVERSAL')}
        ${sel('pEma', 'EMA period (if EMA)', ['9', '20'], '9')}
        ${sel('pTf', 'EMA candles, minutes (if EMA)', ['1', '5'], '1')}
        ${inp('pExit', 'Exit time (fixed)', '09:45')}
        ${inp('pStrike', 'Strike (blank = ATM)', '', 'number', 'step="any"')}
        ${inp('pSl', 'Stop-loss % of premium', 30, 'number')}
        ${inp('pTp', 'Target % of premium', 60, 'number')}
        ${inp('pIv', 'IV % (blank = auto)', '', 'number')}
      </div>
      <div class="toolbar"><button class="btn" id="pRun">Run simulation</button><button class="btn alt" id="pSave">Run and save to journal</button><span id="pMsg" class="err"></span></div>
      <div id="pOut"></div></div>

    <div class="panel"><h3>2. Test my strategy on options <small>every 09:16 / 09:20 trade of the day as one bought ATM call (long) or put (short)</small></h3>
      <div class="form">${sel('sDate', 'Day', dates, state.date)}<label>Exit rule${exitSelect('sExit', state.exitSel)}</label>${inp('sSl', 'Stop-loss % (0 = none)', 0, 'number')}${inp('sTp', 'Target % (0 = none)', 0, 'number')}
        <div><button class="btn" id="sRun">Run strategy test</button></div></div>
      <div id="sOut"></div></div>

    <div class="panel"><h3>2b. Compare exit rules <small>same trades, five exit rules side by side - all trades and the 09:16 top picks</small></h3>
      <div class="form">${sel('cDate', 'Day', dates, state.date)}${inp('cTop', 'Top picks per side', 3, 'number', 'min="1" max="10"')}
        <div><button class="btn" id="cRun">Compare exit rules</button></div></div>
      <div id="cOut"></div></div>

    <div class="panel"><h3>3. Live paper position <small>uses real NSE option prices while the market is open</small></h3>
      <div class="form">
        <label>Stock<input id="lSym" list="symList" placeholder="e.g. RELIANCE"></label>
        ${sel('lInst', 'Option', ['CALL', 'PUT'], 'CALL')}${sel('lAct', 'Action', ['BUY', 'SELL'], 'BUY')}
        ${inp('lLots', 'Lots', 1, 'number', 'min="1"')}${inp('lStrike', 'Strike (blank = ATM)', '', 'number', 'step="any"')}
        <div><button class="btn" id="lOpen">Open paper position</button></div></div>
      <span id="lMsg" class="err"></span><div id="lOut"></div></div>

    <div class="panel"><h3>Journal <small>saved replay trades and live paper trades</small></h3><div id="jOut"></div></div>`;

  const val = id => $('#' + id).value.trim();
  const numOrNull = id => val(id) === '' ? null : +val(id);
  const run = async save => {
    $('#pMsg').textContent = '';
    try {
      const r = await post('/paper/simulate', { date: val('pDate'), symbol: val('pSym'), instrument: val('pInst'), action: val('pAct'), lots: +val('pLots') || 1,
        entryTime: val('pEntry'), exitMode: val('pMode'), exitTime: val('pExit'), emaPeriod: +val('pEma'), emaTf: +val('pTf'), strike: numOrNull('pStrike'), slPct: numOrNull('pSl'), tpPct: numOrNull('pTp'), ivPct: numOrNull('pIv'), save });
      $('#pOut').innerHTML = simResultHtml(r);
      if (save) loadJournal();
    } catch (e) { $('#pMsg').textContent = e.message; $('#pOut').innerHTML = ''; }
  };
  $('#pRun').onclick = () => run(false);
  $('#pSave').onclick = () => run(true);
  if (pf.symbol) run(false);

  $('#sRun').onclick = async () => {
    $('#sOut').innerHTML = '<p class="mut">Running…</p>';
    try {
      const s = await api(`/paper/strategy-test?date=${val('sDate')}&sl=${+val('sSl') || 0}&tp=${+val('sTp') || 0}&${exitParams(val('sExit'))}`);
      $('#sOut').innerHTML = `<div class="cards">
        <div class="card"><div class="k">Trades</div><div class="v">${s.trades}</div></div>
        <div class="card"><div class="k">Win rate</div><div class="v">${nf(s.winRatePct, 0)}%</div><div class="s">${s.wins} wins · ${s.losses} losses</div></div>
        <div class="card"><div class="k">Total P&amp;L (1 lot each)</div><div class="v ${sign(s.totalRs)}">${rs(s.totalRs)}</div></div>
        <div class="card"><div class="k">Average per trade</div><div class="v ${sign(s.avgRs)}">${rs(s.avgRs)}</div><div class="s">avg capital ${inr(s.avgCapitalRs)}</div></div>
        <div class="card"><div class="k">Best / worst</div><div class="v" style="font-size:17px"><span class="pos">${rs(s.bestRs)}</span> / <span class="neg">${rs(s.worstRs)}</span></div></div></div>
        <div id="sTable"></div><p class="note">${s.notes.map(esc).join(' ')}</p>`;
      if (s.rows.length) mountTable('strat', $('#sTable'), [symCol(), col('bias', 'Bias', { left: true, f: r => biasBadge(r.bias) }), col('slot', 'Entry'), col('optionSide', 'Option', { f: r => instBadge(r.optionSide) }),
        numCol('strike', 'Strike'), numCol('entrySpot', 'Spot in'), numCol('entryPremium', 'Premium in'), col('exitTime', 'Exit'), numCol('exitSpot', 'Spot out'), numCol('exitPremium', 'Premium out'),
        col('exitReason', 'Reason', { f: r => exitBadge(r.exitReason) }), pctCol('spotPnlPct', 'Stock move %'), pctCol('pnlPct', 'Option P&L %'), col('pnlRs', 'P&L ₹', { f: r => rsc(r.pnlRs) }), col('lotSize', 'Lot')],
        s.rows, { sortK: 'pnlRs', onRow: r => paperFrom(r.symbol, r.optionSide, r.slot) });
    } catch (e) { $('#sOut').innerHTML = `<p class="err">${esc(e.message)}</p>`; }
  };

  $('#cRun').onclick = async () => {
    $('#cOut').innerHTML = '<p class="mut">Running…</p>';
    try {
      const c = await api(`/paper/compare?date=${val('cDate')}&top=${+val('cTop') || 3}`);
      const best = key => Math.max(...c.variants.map(v => v[key].totalRs));
      const tbl = (title, key) => `<h3>${title}</h3><div class="tablewrap"><table><thead><tr><th class="l">Exit rule</th><th>Trades</th><th>Win rate</th><th>Total ₹</th><th>Avg ₹ / trade</th><th>Best ₹</th><th>Worst ₹</th><th>Avg stock move</th><th>Avg hold</th></tr></thead><tbody>` +
        c.variants.map(v => { const g = v[key]; return `<tr><td class="l"><b>${esc(v.label)}</b> ${g.trades && g.totalRs === best(key) ? badge('best', 'green') : ''}</td><td>${g.trades}</td><td>${nf(g.winRatePct, 0)}%</td><td>${rsc(g.totalRs)}</td><td>${rsc(g.avgRs)}</td><td>${rsc(g.bestRs)}</td><td>${rsc(g.worstRs)}</td><td>${pct(g.avgStockPct)}</td><td>${nf(g.avgHoldMin, 0)} min</td></tr>`; }).join('') + '</tbody></table></div>';
      const keys = c.variants.map(v => v.key);
      const trades = c.topTrades.length ? `<h3>09:16 top picks, trade by trade (₹ for one lot, exit time and reason)</h3><div class="tablewrap"><table><thead><tr><th class="l">Stock</th><th class="l">Side</th><th>Score</th>${c.variants.map(v => `<th>${esc(v.label)}</th>`).join('')}</tr></thead><tbody>` +
        c.topTrades.map(t => `<tr><td class="l"><b>${esc(t.symbol)}</b></td><td class="l">${biasBadge(t.side === 'LONG' ? 'LONG' : 'SHORT')}</td><td>${nf(t.score, 0)}</td>${keys.map(k => `<td>${t.rsByVariant[k] == null ? '–' : rsc(t.rsByVariant[k])}<div class="mut" style="font-size:11px">${esc(t.exitByVariant[k])}</div></td>`).join('')}</tr>`).join('') + '</tbody></table></div>' : '';
      $('#cOut').innerHTML = tbl('All strategy trades of the day', 'all') + tbl(`09:16 top ${+val('cTop') || 3} picks per side`, 'top3') + trades + `<p class="note">${c.notes.map(esc).join(' ')}</p>`;
    } catch (e) { $('#cOut').innerHTML = `<p class="err">${esc(e.message)}</p>`; }
  };

  $('#lOpen').onclick = async () => {
    $('#lMsg').textContent = '';
    try {
      await post('/paper/live/open', { symbol: val('lSym'), instrument: val('lInst'), action: val('lAct'), lots: +val('lLots') || 1, strike: numOrNull('lStrike') });
      loadLive(); loadJournal();
    } catch (e) { $('#lMsg').textContent = e.message; }
  };
  const loadLive = async () => {
    const list = (await api('/paper/live/positions')).filter(p => p.trade.mode === 'LIVE');
    if (!list.length) { $('#lOut').innerHTML = '<p class="note">No open live paper positions.</p>'; return; }
    $('#lOut').innerHTML = '<div id="lTable"></div><div class="toolbar"><button class="btn alt" id="lRefresh">Refresh prices</button></div>';
    mountTable('live', $('#lTable'), [col('id', '#', { f: r => r.trade.id }), col('symbol', 'Stock', { left: true, f: r => `<b>${esc(r.trade.symbol)}</b>` }), col('i', 'Position', { left: true, f: r => `${esc(r.trade.action)} ${esc(r.trade.instrument)} ${nf(r.trade.strike)}` }),
      col('e', 'Expiry', { f: r => r.trade.expiry }), col('lot', 'Qty', { f: r => r.trade.lots * r.trade.lotSize }), col('ep', 'Entry premium', { f: r => nf(r.trade.entryPremium) + ` <span class="mut">${esc(r.trade.entrySrc)}</span>` }),
      numCol('mark', 'Now'), numCol('spot', 'Spot'), col('pnlRs', 'P&L ₹', { f: r => rsc(r.pnlRs) }), pctCol('pnlPct', 'P&L %'), col('src', 'Price', { f: r => r.src }),
      col('x', '', { f: r => `<button class="btn alt" data-close="${r.trade.id}">Close</button>` })], list, { sortK: 'id' });
    $('#lOut').querySelectorAll('[data-close]').forEach(b => b.onclick = async () => { try { await post('/paper/live/close/' + b.dataset.close); loadLive(); loadJournal(); } catch (e) { $('#lMsg').textContent = e.message; } });
    $('#lRefresh').onclick = loadLive;
  };
  const loadJournal = async () => {
    const rows = await api('/paper/journal');
    if (!rows.length) { $('#jOut').innerHTML = '<p class="note">Journal is empty.</p>'; return; }
    const closed = rows.filter(r => r.status === 'CLOSED');
    const total = closed.reduce((a, r) => a + (r.pnlRs || 0), 0), wins = closed.filter(r => r.pnlRs > 0).length;
    $('#jOut').innerHTML = `<p class="note" style="margin:0 0 8px">${closed.length} closed trade(s) · ${closed.length ? nf(wins * 100 / closed.length, 0) : 0}% winners · total ${rs(total)}</p><div id="jTable"></div>`;
    mountTable('jrnl', $('#jTable'), [col('id', '#', { left: true }), col('mode', 'Type'), col('date', 'Day'), col('symbol', 'Stock', { left: true, f: r => `<b>${esc(r.symbol)}</b>` }), col('i', 'Position', { left: true, f: r => `${esc(r.action)} ${esc(r.instrument)} ${nf(r.strike)}` }),
      col('qty', 'Qty', { f: r => r.lots * r.lotSize }), col('entryTime', 'In'), numCol('entryPremium', 'Premium in'), col('exitTime', 'Out', { f: r => r.exitTime || '–' }), col('exitPremium', 'Premium out', { f: r => nf(r.exitPremium) }),
      col('exitReason', 'Reason', { f: r => r.exitReason || r.status }), col('pnlRs', 'P&L ₹', { f: r => r.pnlRs == null ? '–' : rsc(r.pnlRs) }), pctCol('pnlPct', 'P&L %'),
      col('x', '', { f: r => `<button class="btn alt" data-del="${r.id}">Delete</button>` })], rows, { sortK: 'id' });
    $('#jOut').querySelectorAll('[data-del]').forEach(b => b.onclick = async () => { await fetch('/api/paper/journal/' + b.dataset.del, { method: 'DELETE' }); loadJournal(); });
  };
  loadLive().catch(() => { }); loadJournal();
}

/* ---------------------------------------------------------------- auto paper-trader */
function equityChart(days) {
  if (days.length < 1) return '';
  const vals = [0, ...days.map(d => d.cumulativeRs)], labels = ['start', ...days.map(d => d.date.slice(5))];
  return `<h3>Cumulative P&amp;L (₹, 1 lot per trade)</h3>${lineSvg(vals, labels, vals[vals.length - 1] >= 0 ? '#21c17a' : '#f0544f')}`;
}

async function renderAuto(el) {
  await loadStatus();
  const r = await api('/auto/report');
  const s = r.summary;
  el.innerHTML = `
    <div class="panel"><h3>Automatic paper-trader ${r.enabled ? badge('ON', 'green') : badge('OFF', 'grey')}</h3>
      <ol class="steps">
        <li><b>09:16</b> - buys (on paper) an at-the-money <b>CALL</b> for each LONG pick and a <b>PUT</b> for each SHORT pick of the "after 09:15 candle" list (top ${r.picksPerSide} per side), ${r.lots} lot each, at the real NSE ask price.</li>
        <li><b>09:20</b> - the same for new picks from the "after 09:19 candle" list (stocks not already bought at 09:16).</li>
        <li><b>Exit</b> - sold at the real bid price when a candle closes beyond <b>${esc(r.exitLabel)}</b> against the trade (default for auto trading, set in <code>application.yml</code>), when the stock hits the strategy stop, or at 15:15.</li>
        <li>Leave the application running from before 09:05 IST. Positions are checked every minute. No real orders are ever sent.</li>
      </ol>
      <div class="toolbar"><button class="btn alt" id="aRun1">Enter 09:16 picks now</button><button class="btn alt" id="aRun5">Enter 09:20 picks now</button><button class="btn alt" id="aMon">Check exits now</button>
        <span class="mut">(the buttons only work inside the real entry windows)</span></div></div>
    <div class="cards">
      <div class="card"><div class="k">Closed trades</div><div class="v">${s.trades}</div><div class="s">${s.wins} wins · ${s.losses} losses</div></div>
      <div class="card"><div class="k">Win rate</div><div class="v">${s.trades ? nf(s.winRatePct, 0) + '%' : '–'}</div></div>
      <div class="card"><div class="k">Total P&amp;L</div><div class="v ${sign(s.totalRs)}">${s.trades ? rs(s.totalRs) : '–'}</div></div>
      <div class="card"><div class="k">Average per trade</div><div class="v ${sign(s.avgRs)}">${s.trades ? rs(s.avgRs) : '–'}</div></div>
      <div class="card"><div class="k">Best / worst trade</div><div class="v" style="font-size:17px"><span class="pos">${rs(s.bestRs)}</span> / <span class="neg">${rs(s.worstRs)}</span></div></div>
    </div>
    <div class="panel"><h3>Open positions <small>marked to the real option bid</small></h3><div id="aOpen"></div></div>
    <div class="panel">${equityChart(r.days)}<h3>Day by day</h3><div id="aDays"></div></div>
    <div class="panel"><h3>All auto trades</h3><div id="aTrades"></div></div>
    <div class="panel"><h3>Activity</h3><div class="log">${esc(r.log.join('\n') || 'Nothing yet - entries happen at 09:16 and 09:20 on trading days.')}</div></div>`;
  const run = async p => { try { toast((await post(p)).message); setTimeout(() => state.tab === 'auto' && render(), 4000); } catch (e) { toast(e.message); } };
  $('#aRun1').onclick = () => run('/auto/run/C1');
  $('#aRun5').onclick = () => run('/auto/run/C5');
  $('#aMon').onclick = () => run('/auto/monitor');
  if (r.open.length) mountTable('aopen', $('#aOpen'), [col('symbol', 'Stock', { left: true, f: x => `<b>${esc(x.trade.symbol)}</b>` }), col('p', 'Position', { left: true, f: x => `${esc(x.trade.action)} ${esc(x.trade.instrument)} ${nf(x.trade.strike)}` }),
    col('in', 'In at', { f: x => x.trade.entryTime }), col('ep', 'Entry premium', { f: x => nf(x.trade.entryPremium) }), numCol('mark', 'Now'), numCol('spot', 'Stock'), col('pnlRs', 'P&L ₹', { f: x => rsc(x.pnlRs) }), pctCol('pnlPct', 'P&L %'),
    col('n', 'Signal', { left: true, f: x => `<span class="mut">${esc(x.trade.notes)}</span>` })], r.open, { sortK: 'pnlRs' });
  else $('#aOpen').innerHTML = '<p class="note">No open auto positions.</p>';
  if (r.days.length) mountTable('adays', $('#aDays'), [col('date', 'Day', { left: true }), col('trades', 'Trades'), col('wins', 'Winners'), col('pnlRs', 'Day P&L ₹', { f: x => rsc(x.pnlRs) }), col('cumulativeRs', 'Cumulative ₹', { f: x => rsc(x.cumulativeRs) })], r.days, { sortK: 'date' });
  else $('#aDays').innerHTML = '<p class="note">No closed trades yet.</p>';
  if (r.trades.length) mountTable('atr', $('#aTrades'), [col('id', '#', { left: true }), col('date', 'Day'), col('symbol', 'Stock', { left: true, f: x => `<b>${esc(x.symbol)}</b>` }), col('i', 'Position', { left: true, f: x => `${esc(x.action)} ${esc(x.instrument)} ${nf(x.strike)}` }),
    col('qty', 'Qty', { f: x => x.lots * x.lotSize }), col('entryTime', 'In'), numCol('entryPremium', 'Premium in'), col('exitTime', 'Out', { f: x => x.exitTime || '–' }), col('exitPremium', 'Premium out', { f: x => nf(x.exitPremium) }),
    col('exitReason', 'Exit reason', { f: x => exitBadge(x.exitReason) === '–' ? esc(x.exitReason || x.status) : exitBadge(x.exitReason) }), col('pnlRs', 'P&L ₹', { f: x => x.pnlRs == null ? '–' : rsc(x.pnlRs) }), pctCol('pnlPct', 'P&L %'),
    col('entrySrc', 'Price', { f: x => x.entrySrc })], r.trades, { sortK: 'id' });
  else $('#aTrades').innerHTML = '<p class="note">No auto trades yet.</p>';
}

/* ---------------------------------------------------------------- study & prediction */
async function renderStudy(el) {
  await loadStatus();
  const [st, rank] = await Promise.all([api('/db/status'), api('/study/ranking' + q())]);
  const c = st.counts, b = st.backfill;
  el.innerHTML = `
    <div class="cards">
      <div class="card"><div class="k">Daily history</div><div class="v">${c.barDays} days</div><div class="s">${esc(c.firstBar || '–')} → ${esc(c.lastBar || '–')} · ${int(c.barRows)} rows</div></div>
      <div class="card"><div class="k">Live-captured days</div><div class="v">${c.preopenDays}</div><div class="s">${c.minuteDays} with 1-min data · ${c.dayStockDays} analysed</div></div>
      <div class="card"><div class="k">History download</div><div class="v" style="font-size:15px">${b.running ? badge('running ' + b.done + '/' + b.total, 'amber') : badge('idle', 'grey')}</div><div class="s">${esc(b.message)}</div></div>
      <div class="card"><div class="k">Paper trades</div><div class="v">${c.paperTrades}</div><div class="s">in the database</div></div>
    </div>
    <div class="toolbar"><button class="btn" id="stBackfill">Download / update history</button><button class="btn alt" id="stSync">Sync captured days to DB</button>
      <span class="mut">Database: H2 file <code>data/db/fno</code>. Prediction = how often the stock continued after similar gaps (its own record blended with all F&amp;O stocks).</span></div>
    <div class="panel"><h3>Pre-open gap stocks ranked by historical follow-through <small>${esc(state.date)}</small></h3><div id="rankTable"></div></div>
    <div class="panel"><h3>Study one stock</h3><div class="toolbar"><input id="stSym" type="text" placeholder="Symbol e.g. SBIN" list="stList"><datalist id="stList">${(rank || []).map(r => `<option value="${esc(r.symbol)}">`).join('')}</datalist><button class="btn" id="stGo">Study</button></div><div id="stDetail"><p class="note">Pick a stock from the table or type a symbol.</p></div></div>`;
  $('#stBackfill').onclick = async () => { toast((await post('/db/backfill')).message); setTimeout(() => state.tab === 'study' && render(), 2500); };
  $('#stSync').onclick = async () => toast((await post('/db/sync')).message);
  const probBar = p => `<div class="bar"><span style="width:${Math.max(0, Math.min(100, p))}%;background:${p >= 55 ? 'var(--green)' : p <= 45 ? 'var(--red)' : 'var(--amber)'}"></span></div>`;
  if (rank && rank.length) mountTable('rank', $('#rankTable'), [symCol(), col('side', 'Side', { left: true, f: r => biasBadge(r.side) }), pctCol('gapPct', 'Pre-open gap'),
    col('probPct', 'Prob. continues', { f: r => `<b class="${r.probPct >= 55 ? 'pos' : r.probPct <= 45 ? 'neg' : ''}">${nf(r.probPct, 0)}%</b>${probBar(r.probPct)}` }),
    col('sampleDays', 'Own gap days'), col('stockContinuePct', 'Own continuation', { f: r => nf(r.stockContinuePct, 0) + '%' }), col('marketContinuePct', 'Market-wide', { f: r => nf(r.marketContinuePct, 0) + '%' }), pctCol('avgMovePct', 'Avg move after gap'),
    col('avgRangePct', 'Avg daily range', { f: r => nf(r.avgRangePct) + '%' }), col('avgDelivPct', 'Delivery %', { f: r => nf(r.avgDelivPct, 0) + '%' }),
    col('confidence', 'Confidence', { left: true, f: r => badge(r.confidence, r.confidence === 'HIGH' ? 'green' : r.confidence === 'MEDIUM' ? 'amber' : 'grey') }),
    col('realSustainPct', 'Stayed all day (live data)', { f: r => r.realDays ? nf(r.realSustainPct, 0) + '% of ' + r.realDays : '–' })], rank, { sortK: 'probPct', onRow: r => study(r.symbol) });
  else $('#rankTable').innerHTML = '<div class="empty">No pre-open gap stocks for this day yet.</div>';
  const study = async sym => {
    sym = sym.trim().toUpperCase(); if (!sym) return;
    $('#stSym').value = sym;
    const d = await api('/study/' + encodeURIComponent(sym) + q());
    const dir = x => `<div class="card"><div class="k">${x.direction === 'GAP_UP' ? 'After a gap UP' : 'After a gap DOWN'}</div><div class="v">${x.days ? nf(x.continuePct, 0) + '%' : '–'}</div><div class="s">${x.days} days · held gap ${nf(x.heldGapPct, 0)}% · avg move ${pct(x.avgMovePct)}</div></div>`;
    $('#stDetail').innerHTML = `<p><b>${esc(sym)}</b> - ${esc(d.prediction.summary)}</p>
      <div class="cards">${dir(d.up)}${dir(d.down)}<div class="card"><div class="k">History available</div><div class="v">${d.totalDays} days</div><div class="s">avg range ${nf(d.avgRangePct)}% · delivery ${nf(d.avgDelivPct, 0)}%</div></div>
      <div class="card"><div class="k">Today's call</div><div class="v">${d.prediction.side === 'NONE' ? '–' : nf(d.prediction.probPct, 0) + '%'}</div><div class="s">${esc(d.prediction.side)} · confidence ${esc(d.prediction.confidence)}</div></div></div>
      <div id="barTable"></div>`;
    if (d.recent.length) mountTable('bars', $('#barTable'), [col('date', 'Day', { left: true }), numCol('prevClose', 'Prev close'), numCol('open', 'Open'), numCol('high', 'High'), numCol('low', 'Low'), numCol('close', 'Close'),
      col('gap', 'Gap %', { v: r => (r.open / r.prevClose - 1) * 100, f: r => { const g = (r.open / r.prevClose - 1) * 100; return `<span class="${sign(g)}">${pct(g)}</span>`; } }),
      col('day', 'Day %', { v: r => (r.close / r.prevClose - 1) * 100, f: r => { const g = (r.close / r.prevClose - 1) * 100; return `<span class="${sign(g)}">${pct(g)}</span>`; } }),
      col('volume', 'Volume', { f: r => int(r.volume) }), col('delivPct', 'Delivery %', { f: r => nf(r.delivPct, 0) })], d.recent, { sortK: 'date' });
  };
  $('#stGo').onclick = () => study($('#stSym').value);
}

/* ---------------------------------------------------------------- boot */
function tick() {
  const now = new Date().toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false, weekday: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit' });
  $('#clock').textContent = now + ' IST';
}
setInterval(tick, 1000); tick();

// refresh the visible tab every 15 s on trading days between 09:00 and 16:10 IST (not while editing the paper form)
setInterval(() => {
  const ist = new Date(new Date().toLocaleString('en-US', { timeZone: 'Asia/Kolkata' }));
  const mins = ist.getHours() * 60 + ist.getMinutes(), wd = ist.getDay();
  if (state.tab === 'paper' || state.tab === 'study') return;
  if (wd > 0 && wd < 6 && mins >= 540 && mins <= 970 && $('#modal').classList.contains('hidden') && !document.hidden) render();
}, 15000);

loadStatus().then(render).catch(e => { $('#tab-picks').innerHTML = `<div class="empty">${esc(e.message)}</div>`; });

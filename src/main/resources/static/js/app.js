const confidenceHistory = [];
let lastStatsTime = 0;

document.addEventListener('DOMContentLoaded', () => {
    initSvgConnections();
    connectWebSocket();
    initStaleChecker();
});

const edges = [
    { from: 'node-scanner', to: 'node-bot' },
    { from: 'node-weka',    to: 'node-bot' },
    { from: 'node-weather', to: 'node-bot' },
    { from: 'node-bot',     to: 'node-spread' },
    { from: 'node-bot',     to: 'node-inventory' },
    { from: 'node-bot',     to: 'node-vpin' },
    { from: 'node-spread',  to: 'node-profit' },
    { from: 'node-profit',  to: 'node-bankroll' },
    { from: 'node-vpin',    to: 'node-kill' }
];

function initSvgConnections() {
    const svg = document.getElementById('connections');
    
    function drawLines() {
        svg.innerHTML = '';
        const svgRect = svg.getBoundingClientRect();
        
        edges.forEach(edge => {
            const fromEl = document.getElementById(edge.from);
            const toEl = document.getElementById(edge.to);
            if (!fromEl || !toEl) return;

            const fromPos = getNodeCenter(fromEl, svgRect);
            const toPos = getNodeCenter(toEl, svgRect);

            const line = document.createElementNS('http://www.w3.org/2000/svg', 'line');
            line.setAttribute('x1', fromPos.x);
            line.setAttribute('y1', fromPos.y);
            line.setAttribute('x2', toPos.x);
            line.setAttribute('y2', toPos.y);
            line.setAttribute('class', 'conn-line');
            svg.appendChild(line);
        });
    }

    drawLines();
    window.addEventListener('resize', drawLines);
    setTimeout(drawLines, 100);
}

function getNodeCenter(el, svgRect) {
    const rect = el.getBoundingClientRect();
    return {
        x: rect.left + rect.width / 2 - svgRect.left,
        y: rect.top + rect.height / 2 - svgRect.top
    };
}

let stompClient = null;

function connectWebSocket() {
    const socket = new SockJS('/spreadbot-ws');
    stompClient = Stomp.over(socket);
    stompClient.debug = null;
    
    stompClient.connect({}, function (frame) {
        stompClient.subscribe('/topic/stats', function (message) {
            handleStats(JSON.parse(message.body));
        });
        stompClient.subscribe('/topic/events', function (message) {
            handleEvent(JSON.parse(message.body));
        });
            stompClient.subscribe('/topic/ai-insights', function(msg) {
                const insight = JSON.parse(msg.body);
                handleAiInsight(insight);
            });
    }, function(error) {
        setTimeout(connectWebSocket, 5000);
    });
}

function handleStats(stats) {
    const setVal = (id, val) => {
        const el = document.getElementById(id);
        if (el) el.innerText = val;
    };

    setVal('hdr-latency', stats.latency + 'ms');
    setVal('hdr-ops', stats.ops.toLocaleString());
    setVal('hdr-fill', stats.fillRate + '%');
    setVal('hdr-dps', '$' + stats.dps);
    setVal('hdr-dph', '$' + Math.floor(stats.dph));
    setVal('hdr-uptime', stats.uptime || '00:00:00');
    setVal('hdr-trades', stats.trades);
    setVal('hdr-vpin', stats.vpin);
    setVal('val-vpin', stats.vpin);

    const confPct = stats.aiConfidence != null ? Math.round(stats.aiConfidence * 100) : null;
    const accEl = document.getElementById('val-accuracy');
    if (accEl) {
        accEl.innerText = confPct != null ? confPct + '%' : '--';
        accEl.className = 'node-val ' + (confPct == null ? '' : confPct >= 70 ? 'conf-green' : confPct >= 50 ? 'conf-yellow' : 'conf-red');
    }
    if (confPct != null) {
        confidenceHistory.push(confPct);
        if (confidenceHistory.length > 30) confidenceHistory.shift();
        drawSparkline();
    }

    lastStatsTime = Date.now();
    updateSkippedBadge(stats.skippedMarkets || 0);

    setVal('val-ollama', stats.claudeModel ? stats.claudeModel + ': SYNCED' : 'READY');
    setVal('val-sentiment', stats.sentiment != null ? Number(stats.sentiment).toFixed(2) : '--');
    setVal('val-bot-trades', stats.trades);
    setVal('ftr-trades', stats.trades);
    setVal('ftr-fill', '$' + Number(stats.totalVolume).toLocaleString());
    setVal('val-spreads', '$' + Number(stats.spread || 0).toFixed(3));
    const formatPnL = (val) => {
        const v = Number(val);
        return (v >= 0 ? '+' : '-') + '$' + Math.abs(v).toFixed(2);
    };
    const getPnLClass = (val) => (Number(val) >= 0 ? 'green' : 'loss-red');

    // Graph node: REALIZED
    const profit = stats.profit;
    const profitEl = document.getElementById('val-profit');
    if (profitEl) {
        profitEl.innerText = formatPnL(profit);
        profitEl.className = 'node-val ' + getPnLClass(profit);
    }
    // Graph node: wins / losses sub-text
    const winsEl = document.getElementById('val-gross-wins');
    if (winsEl) winsEl.innerText = '+$' + Math.abs(Number(stats.grossWins || 0)).toFixed(2);
    const lossesEl = document.getElementById('val-gross-losses');
    if (lossesEl) lossesEl.innerText = '-$' + Math.abs(Number(stats.grossLosses || 0)).toFixed(2);

    // Hero header: REALIZED
    const realizedHdr = document.getElementById('val-realized-hdr');
    if (realizedHdr) {
        realizedHdr.innerText = formatPnL(profit);
        realizedHdr.className = 'hero-val ' + getPnLClass(profit);
    }
    const winsHdr = document.getElementById('val-gross-wins-hdr');
    if (winsHdr) winsHdr.innerText = '+$' + Math.abs(Number(stats.grossWins || 0)).toFixed(2);
    const lossesHdr = document.getElementById('val-gross-losses-hdr');
    if (lossesHdr) lossesHdr.innerText = '-$' + Math.abs(Number(stats.grossLosses || 0)).toFixed(2);

    // Hero header: simulated MM fills, kept apart from real P&L
    const mmSimHdr = document.getElementById('val-mm-sim-hdr');
    if (mmSimHdr) mmSimHdr.innerText = formatPnL(Number(stats.mmSimProfit || 0) + Number(stats.mmSimUnrealized || 0));

    // Hero header + graph node: BANKROLL
    const bankrollFormatted = '$' + Number(stats.bankroll).toFixed(2);
    const bankrollHdr = document.getElementById('val-bankroll');
    if (bankrollHdr) bankrollHdr.innerText = bankrollFormatted;
    setVal('val-bankroll-node', bankrollFormatted);

    // Hero header + footer: NET GAIN
    const sessionPnL = stats.sessionPnL;
    const sPnlHdr = document.getElementById('val-session-pnl-hdr');
    if (sPnlHdr) {
        sPnlHdr.innerText = formatPnL(sessionPnL);
        sPnlHdr.className = 'hero-val ' + getPnLClass(sessionPnL);
    }
    const sPnlFtr = document.getElementById('val-session-pnl-ftr');
    if (sPnlFtr) {
        sPnlFtr.innerText = formatPnL(sessionPnL);
        sPnlFtr.className = 'session-pnl ' + getPnLClass(sessionPnL);
    }
    
    setVal('val-vpin', stats.vpin);
    
    let inv = stats.inventory;
    const invEl = document.getElementById('val-inventory');
    if (invEl) invEl.innerText = (inv > 0 ? '+' : '') + inv;

    _latestTradeHistory = stats.history || [];
    _latestPositions = stats.positions || [];
    _latestArbPairs = stats.arbPairs?.pairs || [];
    renderPositions(_latestPositions);
    renderHistory(_latestTradeHistory);
    if (stats.arbPairs) renderArbPairs(stats.arbPairs);
    renderEdgeStats(stats);
    renderRiskOfRuin(stats.riskOfRuin);
    renderAnalytics(stats);

    // Build badge — show once git metadata arrives
    if (stats.buildNumber) {
        const badge = document.getElementById('build-badge');
        if (badge) {
            const commit = stats.buildCommit ? ' · ' + stats.buildCommit : '';
            badge.innerText = 'BUILD #' + stats.buildNumber + commit;
            badge.style.display = 'block';
        }
    }
}

function switchTab(tab) {
    ['open', 'history', 'arb', 'edge'].forEach(t => {
        const c = document.getElementById('container-' + t);
        const b = document.getElementById('tab-' + t);
        if (c) c.style.display = 'none';
        if (b) b.classList.remove('active');
    });

    document.getElementById('container-' + tab).style.display = 'block';
    document.getElementById('tab-' + tab).classList.add('active');

    // Show export buttons contextually per tab
    const isHistory = tab === 'history';
    const isOpen    = tab === 'open';
    document.getElementById('btn-copy-trades')?.classList.toggle('visible', isHistory);
    document.getElementById('btn-export-csv')?.classList.toggle('visible', isHistory);
    document.getElementById('btn-copy-positions')?.classList.toggle('visible', isOpen);
    document.getElementById('btn-export-positions-csv')?.classList.toggle('visible', isOpen);
}

function renderHistory(trades) {
    const body = document.getElementById('history-body');
    if (!body) return;
    
    body.innerHTML = '';
    
    if (!trades || trades.length === 0) {
        body.innerHTML = '<tr><td colspan="5" style="text-align:center; opacity:0.3; padding:25px; font-size:9px; letter-spacing:1px;">NO TRADE HISTORY</td></tr>';
        return;
    }

    // Reverse to show latest first
    [...trades].reverse().forEach(t => {
        const row = document.createElement('tr');
        const time = new Date(t.timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
        const pnl = t.realizedPnL || 0;
        const pnlClass = pnl > 0 ? 'pnl-pos' : (pnl < 0 ? 'pnl-neg' : '');
        const pnlDisplay = pnl === 0
            ? '<span style="opacity:0.25;font-size:10px;letter-spacing:1px;">—</span>'
            : `${pnl > 0 ? '+$' : '-$'}${Math.abs(pnl).toFixed(4)}`;

        row.innerHTML = `
            <td style="color: var(--accent-cyan); font-size: 11px; font-weight: 700; font-family: 'JetBrains Mono';">${time}</td>
            <td style="font-weight: 700;">${t.asset}</td>
            <td class="${t.side === 'BUY' ? 'pos-buy' : 'pos-sell'}">${t.side}</td>
            <td>${t.qty}</td>
            <td style="font-family: 'JetBrains Mono';">$${Number(t.price).toFixed(3)}</td>
            <td class="${pnlClass}" style="font-family: 'JetBrains Mono';">${pnlDisplay}</td>
            <td>${stratBadge(t.strategy)}</td>
        `;
        body.appendChild(row);
    });
}

function renderArbPairs(arbData) {
    const openCount = arbData.openCount || 0;
    const locked    = arbData.totalLocked  || '0.0000';
    const settled   = arbData.totalSettled || '0.0000';

    const setVal = (id, val) => { const el = document.getElementById(id); if (el) el.innerText = val; };
    setVal('arb-open-count', openCount);
    setVal('arb-locked',  '+$' + locked);
    setVal('arb-settled', '+$' + settled);

    const body = document.getElementById('arb-body');
    if (!body) return;
    body.innerHTML = '';

    const pairs = arbData.pairs || [];
    if (!pairs.length) {
        body.innerHTML = '<tr><td colspan="7" style="text-align:center;opacity:0.3;padding:18px;font-size:9px;letter-spacing:1px;">NO ACTIVE ARB PAIRS — SCANNING SHORT-DURATION MARKETS</td></tr>';
        return;
    }

    [...pairs].reverse().forEach(p => {
        const tr = document.createElement('tr');
        const status = p.resolved
            ? `<span class="pnl-pos">SETTLED +$${p.settledProfit}</span>`
            : `<span style="color:var(--teal)">OPEN</span>`;
        tr.innerHTML = `
            <td style="color:var(--text-dim);font-size:9px">${p.pairId}</td>
            <td style="max-width:200px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${p.question}</td>
            <td class="pos-buy">$${p.yesCost}</td>
            <td class="pos-buy">$${p.noCost}</td>
            <td class="pnl-pos">+$${p.lockedProfit}</td>
            <td>${stratBadge('GABAGOOL')}</td>
            <td>${status}</td>
        `;
        body.appendChild(tr);
    });
}

const STRATEGY_LABELS = {
    'MARKET_MAKING':   { label: 'MM',         color: 'var(--green)' },
    'WEATHER_ARB':     { label: 'WEATHER',     color: 'var(--accent)' },
    'STRUCTURAL_ARB':  { label: 'STRUCT',      color: 'var(--purple)' },
    'GABAGOOL':        { label: 'GABAGOOL',    color: 'var(--teal)' },
    'BTC_FAIR_VALUE':  { label: 'BTC',         color: 'var(--amber)' },
};
function stratBadge(strategy) {
    const s = STRATEGY_LABELS[strategy] || { label: strategy || 'MM', color: 'var(--text-dim)' };
    return `<span style="font-size:8px;letter-spacing:1px;padding:1px 5px;border-radius:2px;border:1px solid ${s.color};color:${s.color}">${s.label}</span>`;
}

function renderPositions(positions) {
    const body = document.getElementById('positions-body');
    if (!body) return;
    
    body.innerHTML = '';
    
    if (!positions || positions.length === 0) {
        body.innerHTML = '<tr><td colspan="7" style="text-align:center; opacity:0.3; padding:25px; font-size:9px; letter-spacing:1px;">NO OPEN POSITIONS</td></tr>';
        return;
    }
    
    positions.forEach(pos => {
        const tr = document.createElement('tr');
        const pnl = pos.pnl || 0;
        const pnlClass = pnl >= 0 ? 'pnl-pos' : 'pnl-neg';
        const sideClass = pos.side === 'BUY' ? 'pos-buy' : 'pos-sell';
        
        tr.innerHTML = `
            <td>${pos.ticker}</td>
            <td class="${sideClass}">${pos.side}</td>
            <td>${pos.size}</td>
            <td>$${Number(pos.entryPrice).toFixed(3)}</td>
            <td class="mark-price">$${Number(pos.lastPrice).toFixed(3)}</td>
            <td class="${pnlClass}">${(pnl >= 0 ? '+$' : '-$')}${Math.abs(pnl).toFixed(2)}</td>
            <td>${stratBadge(pos.strategy)}</td>
        `;
        body.appendChild(tr);
    });
}

// Latest snapshots — kept in sync via handleStats
let _latestTradeHistory = [];
let _latestPositions = [];
let _latestArbPairs = [];

function handleEvent(event) {
    addLogEntry(event);
    triggerNodePulse(event.type);

    if (event.type === 'SOLAR_UPDATE') {
        const val = event.message.split(': ')[1];
        if (val) document.getElementById('solar-multiplier').innerText = val + 'x';
    }
    if (event.type === 'TEST_FILL' && event.message.includes('Phase:')) {
        const phase = event.message.split('Phase: ')[1]?.replace(']', '');
        if (phase) document.getElementById('market-phase').innerText = phase;
    }
    if (event.type === 'KILL_SWITCH') {
        const kill = document.getElementById('node-kill');
        if (kill) {
            kill.classList.add('kill-active');
            kill.querySelector('.node-val').innerText = 'TRIPPED';
            kill.querySelector('.node-sub').innerText = 'HALTED';
        }
    }
    if (event.type === 'STOP_LOSS' || event.type === 'TAKE_PROFIT') {
        triggerNodePulse('node-profit');
    }
    // ARB ENGINE node: update gap display
    if (event.type === 'WEATHER_ARB') {
        const gapEl = document.getElementById('val-weather');
        if (gapEl && event.data != null) gapEl.innerText = '+' + event.data + 'pt';
        flashStratStatus('strat-status-structural', 'FIRED');
    }
    // Gabagool events
    if (event.type === 'GABAGOOL_ENTRY') {
        triggerNodePulse('WEATHER_ARB');
        const gapEl = document.getElementById('val-weather');
        if (gapEl && event.data != null) gapEl.innerText = '+' + event.data + 'pt';
        flashStratStatus('strat-status-gabagool', 'ENTERED');
    }
    if (event.type === 'GABAGOOL_SETTLE') {
        triggerNodePulse('SPREAD');
        flashStratStatus('strat-status-gabagool', 'SETTLED');
    }
    if (event.type === 'TRADE' || event.type === 'AUDIT_PASS') {
        flashStratStatus('strat-status-weather', 'FIRED');
    }
    if (event.type === 'TEST_FILL') {
        flashStratStatus('strat-status-mm', 'FILLED');
    }
    if (event.type === 'SCAN_INSIGHT') {
        const msg = event.message || '';
        const flag = msg.startsWith('GREEN') ? 'GREEN' : msg.startsWith('RED') ? 'RED' : 'YELLOW';
        const scanEl = document.getElementById('val-scanner');
        if (scanEl) {
            scanEl.innerText = flag;
            scanEl.className = 'node-val ' + (flag === 'GREEN' ? 'conf-green' : flag === 'RED' ? 'conf-red' : 'conf-yellow');
        }
        triggerNodePulse('SCAN_INSIGHT');
    }
}

function flashStratStatus(id, label) {
    const el = document.getElementById(id);
    if (!el) return;
    const prev = el.innerText;
    const prevClass = el.className;
    el.innerText = label;
    el.className = 'strat-status fired';
    setTimeout(() => {
        el.innerText = prev;
        el.className = prevClass;
    }, 3000);
}

/* ─── Export helpers ──────────────────────────────────────────────────────── */

function copyTrades() {
    if (!_latestTradeHistory.length) { alert('No trades to copy.'); return; }
    const header = 'TIME\tASSET\tSIDE\tQTY\tPRICE\tREALIZED P&L';
    const rows = [..._latestTradeHistory].reverse().map(t => {
        const time = new Date(t.timestamp).toLocaleTimeString();
        const pnl  = (t.realizedPnL >= 0 ? '+' : '') + Number(t.realizedPnL).toFixed(4);
        return [time, t.asset, t.side, t.qty, Number(t.price).toFixed(4), pnl].join('\t');
    });
    navigator.clipboard.writeText([header, ...rows].join('\n'))
        .then(() => {
            const btn = document.getElementById('btn-copy-trades');
            if (btn) { btn.innerText = '✓ COPIED'; setTimeout(() => { btn.innerHTML = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5"><rect x="5" y="5" width="9" height="9" rx="1.5"/><path d="M11 5V3.5A1.5 1.5 0 0 0 9.5 2h-6A1.5 1.5 0 0 0 2 3.5v6A1.5 1.5 0 0 0 3.5 11H5"/></svg> COPY'; }, 2000); }
        })
        .catch(() => alert('Clipboard unavailable — try EXPORT CSV instead.'));
}

function exportCSV() {
    if (!_latestTradeHistory.length) { alert('No trades to export.'); return; }
    const header = 'timestamp,asset,side,qty,price,realized_pnl';
    const rows = [..._latestTradeHistory].reverse().map(t =>
        [t.timestamp, `"${t.asset}"`, t.side, t.qty,
         Number(t.price).toFixed(6), Number(t.realizedPnL).toFixed(6)].join(',')
    );
    const csv  = [header, ...rows].join('\n');
    const blob = new Blob([csv], { type: 'text/csv' });
    const url  = URL.createObjectURL(blob);
    const a    = document.createElement('a');
    a.href     = url;
    a.download = `spread-engine-trades-${new Date().toISOString().slice(0,10)}.csv`;
    a.click();
    URL.revokeObjectURL(url);
}

function copyPositions() {
    if (!_latestPositions.length) { alert('No open positions to copy.'); return; }
    const header = 'ASSET\tSIDE\tSIZE\tENTRY\tMARK\tUNREALIZED P&L';
    const rows = _latestPositions.map(p => {
        const pnl = (p.pnl >= 0 ? '+' : '') + Number(p.pnl).toFixed(4);
        return [p.ticker, p.side, p.size, Number(p.entryPrice).toFixed(4), Number(p.lastPrice).toFixed(4), pnl].join('\t');
    });
    navigator.clipboard.writeText([header, ...rows].join('\n'))
        .then(() => {
            const btn = document.getElementById('btn-copy-positions');
            if (btn) { btn.innerText = '✓ COPIED'; setTimeout(() => { btn.innerHTML = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5"><rect x="5" y="5" width="9" height="9" rx="1.5"/><path d="M11 5V3.5A1.5 1.5 0 0 0 9.5 2h-6A1.5 1.5 0 0 0 2 3.5v6A1.5 1.5 0 0 0 3.5 11H5"/></svg> COPY'; }, 2000); }
        })
        .catch(() => alert('Clipboard unavailable — try EXPORT CSV instead.'));
}

function exportPositionsCSV() {
    if (!_latestPositions.length) { alert('No open positions to export.'); return; }
    const header = 'asset,side,size,entry_price,mark_price,unrealized_pnl';
    const rows = _latestPositions.map(p =>
        [`"${p.ticker}"`, p.side, p.size,
         Number(p.entryPrice).toFixed(6), Number(p.lastPrice).toFixed(6),
         Number(p.pnl).toFixed(6)].join(',')
    );
    const csv  = [header, ...rows].join('\n');
    const blob = new Blob([csv], { type: 'text/csv' });
    const url  = URL.createObjectURL(blob);
    const a    = document.createElement('a');
    a.href     = url;
    a.download = `spread-engine-positions-${new Date().toISOString().slice(0,10)}.csv`;
    a.click();
    URL.revokeObjectURL(url);
}

function exportAll() {
    const ts = new Date().toISOString().replace('T', ' ').slice(0, 19);
    const lines = [];

    // ── Section 1: Open Positions ──────────────────────────────────────────
    lines.push('=== OPEN POSITIONS ===');
    lines.push(`Exported: ${ts}`);
    lines.push('asset,side,size,entry_price,mark_price,unrealized_pnl');
    if (_latestPositions.length) {
        _latestPositions.forEach(p => {
            lines.push([`"${p.ticker}"`, p.side, p.size,
                Number(p.entryPrice).toFixed(6), Number(p.lastPrice).toFixed(6),
                Number(p.pnl).toFixed(6)].join(','));
        });
    } else {
        lines.push('(no open positions)');
    }

    lines.push('');

    // ── Section 2: Trade History ───────────────────────────────────────────
    lines.push('=== TRADE HISTORY ===');
    lines.push('time,asset,side,qty,price,realized_pnl');
    if (_latestTradeHistory.length) {
        [..._latestTradeHistory].reverse().forEach(t => {
            const pnl = t.realizedPnl != null ? Number(t.realizedPnl).toFixed(6) : '';
            lines.push([t.time || '', `"${t.ticker}"`, t.side, t.qty,
                Number(t.price).toFixed(6), pnl].join(','));
        });
    } else {
        lines.push('(no trade history)');
    }

    lines.push('');

    // ── Section 3: Arb Pairs ───────────────────────────────────────────────
    lines.push('=== ARB PAIRS (GABAGOOL) ===');
    lines.push('pair_id,market,yes_cost,no_cost,locked_profit,status,settled_profit,opened_at');
    if (_latestArbPairs.length) {
        [..._latestArbPairs].reverse().forEach(p => {
            const status = p.resolved ? 'SETTLED' : 'OPEN';
            lines.push([p.pairId, `"${p.question}"`, p.yesCost, p.noCost,
                p.lockedProfit, status, p.settledProfit, p.openedAt].join(','));
        });
    } else {
        lines.push('(no arb pairs)');
    }

    const csv  = lines.join('\n');
    const blob = new Blob([csv], { type: 'text/csv' });
    const url  = URL.createObjectURL(blob);
    const a    = document.createElement('a');
    a.href     = url;
    a.download = `spread-engine-full-export-${new Date().toISOString().slice(0,10)}.csv`;
    a.click();
    URL.revokeObjectURL(url);
}

function addLogEntry(event) {
    const stream = document.getElementById('event-stream');
    if (!stream) return;
    const now = new Date();
    const timeStr = now.toTimeString().split(' ')[0];
    
    const div = document.createElement('div');
    div.className = 'log-entry';
    
    let msgClass = '';
    if (event.type === 'SPREAD' || event.type === 'MEAN_REVERT' || event.type === 'WEATHER_ARB'
        || event.type === 'TRADE' || event.type === 'TEST_FILL' || event.type === 'AUDIT_PASS'
        || event.type === 'TAKE_PROFIT' || event.type === 'GABAGOOL_ENTRY' || event.type === 'GABAGOOL_SETTLE') {
        msgClass = 'green';
    } else if (event.type === 'SIM_WEATHER_ARB') {
        msgClass = 'sim-event'; // grey — simulation noise, not a real trade signal
    } else if (event.type === 'SCAN_INSIGHT') {
        const msg = event.message || '';
        msgClass = msg.startsWith('GREEN') ? 'green' : msg.startsWith('RED') ? 'loss-red' : 'amber';
    } else if (event.type === 'SOLAR_UPDATE') {
        msgClass = 'blue';
    } else if (event.type === 'AUDIT_VETO' || event.type === 'STOP_LOSS') {
        msgClass = 'loss-red';
    } else if (event.type === 'KILL_SWITCH') {
        msgClass = 'loss-red';
    }
    
    div.innerHTML = `<span class="log-time">${timeStr}</span> <span class="log-event ${msgClass}">${event.message}</span>`;
    
    stream.appendChild(div);
    if (stream.children.length > 50) {
        stream.removeChild(stream.firstChild);
    }
    stream.scrollTop = stream.scrollHeight;
}

function handleAiInsight(insight) {
    // Confidence Meter
    document.getElementById('conf-meter').style.width = insight.confidence + '%';
    document.getElementById('conf-value').innerText = insight.confidence + '%';

    // Sentiment Pill
    const sPill = document.getElementById('sentiment-pill');
    if (insight.sentiment > 0.6) {
        sPill.innerText = 'BULLISH';
        sPill.className = 'sentiment-pill sentiment-bullish';
    } else if (insight.sentiment < 0.4) {
        sPill.innerText = 'BEARISH';
        sPill.className = 'sentiment-pill sentiment-bearish';
    } else {
        sPill.innerText = 'NEUTRAL';
        sPill.className = 'sentiment-pill';
    }

    // TA Badges
    const rBadge = document.getElementById('rsi-badge');
    rBadge.innerText = 'RSI ' + insight.rsi.toFixed(0);
    if (insight.rsi > 70 || insight.rsi < 30) rBadge.classList.add('active');
    else rBadge.classList.remove('active');

    const mBadge = document.getElementById('macd-badge');
    mBadge.innerText = 'MACD ' + insight.macd;
    if (insight.macd === 'BULL') mBadge.classList.add('active');
    else mBadge.classList.remove('active');

    // Trigger Pulse from Brain Node
    triggerNodePulse('WEKA_INSIGHT');
}

function triggerNodePulse(type) {
    switch(type) {
        case 'WEKA_INSIGHT':
            pulseNode('node-weka', 0);
            spawnParticle('node-weka', 'node-bot');
            break;
        case 'TRADE':
        case 'TEST_FILL':
            spawnParticle('node-scanner', 'node-bot', () => {
                pulseNode('node-bot', 0);
            });
            break;
        case 'SPREAD': 
            spawnParticle('node-bot', 'node-spread', () => {
                pulseNode('node-spread', 0);
                spawnParticle('node-spread', 'node-profit', () => {
                    pulseNode('node-profit', 0);
                });
            });
            break;
        case 'VPIN': 
            spawnParticle('node-bot', 'node-vpin', () => {
                pulseNode('node-vpin', 0);
                if (parseFloat(document.getElementById('val-vpin').innerText) > 0.3) {
                    spawnParticle('node-vpin', 'node-kill', () => {
                        pulseNode('node-kill', 0);
                    });
                }
            });
            break;
        case 'MEAN_REVERT':
            spawnParticle('node-weka', 'node-bot', () => {
                pulseNode('node-bot', 0);
            });
            break;
        case 'SCAN_INSIGHT':
            pulseNode('node-scanner', 0);
            spawnParticle('node-scanner', 'node-bot');
            break;
        case 'WEATHER_ARB':
            spawnParticle('node-weather', 'node-bot', () => {
                pulseNode('node-bot', 0);
                spawnParticle('node-bot', 'node-spread', () => {
                    pulseNode('node-spread', 0);
                });
            });
            break;
        case 'INVENTORY': 
            spawnParticle('node-bot', 'node-inventory', () => {
                pulseNode('node-inventory', 0);
            });
            break;
    }
}

function spawnParticle(fromId, toId, callback) {
    const fromEl = document.getElementById(fromId);
    const toEl = document.getElementById(toId);
    if (!fromEl || !toEl) return;

    const svgRect = document.getElementById('connections').getBoundingClientRect();
    const fromPos = getNodeCenter(fromEl, svgRect);
    const toPos = getNodeCenter(toEl, svgRect);

    const dot = document.createElement('div');
    dot.className = 'ping-dot';
    dot.style.left = fromPos.x + 'px';
    dot.style.top = fromPos.y + 'px';
    document.querySelector('.graph-area').appendChild(dot);

    const duration = 600; 
    const startTime = performance.now();

    function animate(currentTime) {
        const elapsed = currentTime - startTime;
        const progress = Math.min(elapsed / duration, 1);

        const currentX = fromPos.x + (toPos.x - fromPos.x) * progress;
        const currentY = fromPos.y + (toPos.y - fromPos.y) * progress;

        dot.style.left = currentX + 'px';
        dot.style.top = currentY + 'px';

        if (progress < 1) {
            requestAnimationFrame(animate);
        } else {
            dot.remove();
            if (callback) callback();
        }
    }
    requestAnimationFrame(animate);
}

function pulseNode(id, delay) {
    setTimeout(() => {
        const el = document.getElementById(id);
        if (!el) return;
        el.classList.add('pulse');
        setTimeout(() => {
            el.classList.remove('pulse');
        }, 400);
    }, delay);
}

function drawSparkline() {
    const canvas = document.getElementById('weka-sparkline');
    if (!canvas || confidenceHistory.length < 2) return;
    const ctx = canvas.getContext('2d');
    const w = canvas.width, h = canvas.height;
    ctx.clearRect(0, 0, w, h);

    const min = Math.min(...confidenceHistory);
    const max = Math.max(...confidenceHistory);
    const range = max - min || 1;

    const last = confidenceHistory[confidenceHistory.length - 1];
    const lineColor = last >= 70 ? '#00ff66' : last >= 50 ? '#ffcc00' : '#ff7171';

    ctx.beginPath();
    ctx.strokeStyle = lineColor;
    ctx.lineWidth = 1.5;
    ctx.shadowColor = lineColor;
    ctx.shadowBlur = 4;
    confidenceHistory.forEach((val, i) => {
        const x = (i / (confidenceHistory.length - 1)) * w;
        const y = h - ((val - min) / range) * (h - 2) - 1;
        i === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
    });
    ctx.stroke();
}

function initStaleChecker() {
    lastStatsTime = Date.now();
    setInterval(() => {
        const stale = lastStatsTime > 0 && (Date.now() - lastStatsTime) > 10000;
        document.body.classList.toggle('is-stale', stale);
        const badge = document.getElementById('stale-badge');
        if (badge) badge.style.display = stale ? 'flex' : 'none';
    }, 2000);
}

function updateSkippedBadge(count) {
    const badge = document.getElementById('skipped-badge');
    if (!badge) return;
    if (count > 0) {
        badge.innerText = count + ' SKIPPED';
        badge.style.display = 'flex';
    } else {
        badge.style.display = 'none';
    }
}

// ─── FLIP UI / Analytics Panel ───────────────────────────────────────────────

let _analyticsMode = false;
let _latestStats   = null; // full stats snapshot for re-render on flip

function flipUI() {
    _analyticsMode = !_analyticsMode;
    const mainContent  = document.querySelector('.main-content');
    const analyticsPanel = document.getElementById('analytics-panel');
    const btn = document.getElementById('flip-btn');

    if (_analyticsMode) {
        mainContent.style.display   = 'none';
        analyticsPanel.style.display = 'flex';
        if (btn) btn.classList.add('active');
        if (_latestStats) renderAnalytics(_latestStats);
    } else {
        mainContent.style.display    = '';
        analyticsPanel.style.display = 'none';
        if (btn) btn.classList.remove('active');
    }
}

function renderAnalytics(stats) {
    _latestStats = stats;
    if (!_analyticsMode) return; // don't render while hidden
    renderPnlCurve(stats.history || []);
    renderStratBreakdown(stats.stratBreakdown || {});
    renderReputation(stats.marketPerf || []);
}

// ── PnL Curve ─────────────────────────────────────────────────────────────────
function renderPnlCurve(history) {
    const svg = document.getElementById('pnl-chart');
    if (!svg) return;

    // Compute cumulative PnL series from history (chronological order)
    const sorted = [...history].reverse(); // history is newest-first
    let cum = 0;
    const points = [{t: 0, v: 0}];
    // Real strategies only: simulated MM fills can't lose, so they'd draw a fake winning streak.
    sorted.filter(t => (t.strategy || 'MARKET_MAKING') !== 'MARKET_MAKING' && Number(t.realizedPnL || 0) !== 0)
        .forEach((t, i) => {
            cum += Number(t.realizedPnL || 0);
            points.push({t: i + 1, v: cum});
        });
    if (points.length < 2) {
        svg.innerHTML = '<text x="50%" y="50%" text-anchor="middle" fill="rgba(255,255,255,0.2)" font-size="11" font-family="monospace">NO REAL CLOSED TRADES YET (MM SIM EXCLUDED)</text>';
        return;
    }

    const W = svg.clientWidth  || 600;
    const H = svg.clientHeight || 120;
    const pad = {t: 12, r: 12, b: 24, l: 44};
    const xs = W - pad.l - pad.r;
    const ys = H - pad.t - pad.b;

    const minV = Math.min(0, ...points.map(p => p.v));
    const maxV = Math.max(0, ...points.map(p => p.v));
    const rangeV = maxV - minV || 0.001;

    const px = i => pad.l + (i / (points.length - 1)) * xs;
    const py = v => pad.t + (1 - (v - minV) / rangeV) * ys;

    // Zero line
    const zy = py(0);
    let d = `M${px(0)},${py(points[0].v)}`;
    for (let i = 1; i < points.length; i++) d += ` L${px(i)},${py(points[i].v)}`;

    // Fill path (closed)
    const fill = d + ` L${px(points.length-1)},${zy} L${px(0)},${zy} Z`;

    const isPos = cum >= 0;
    const lineCol = isPos ? '#4dffb4' : '#f06070';
    const fillCol = isPos ? 'rgba(77,255,180,0.12)' : 'rgba(240,96,112,0.12)';

    // Y-axis labels
    const yLabels = [minV, 0, maxV].filter((v, i, a) => a.indexOf(v) === i);
    const yLabelsSvg = yLabels.map(v =>
        `<text x="${pad.l - 4}" y="${py(v) + 4}" text-anchor="end" fill="rgba(255,255,255,0.35)"
         font-size="9" font-family="monospace">${v >= 0 ? '+' : ''}$${Math.abs(v).toFixed(3)}</text>`
    ).join('');

    // Current value label
    const lastPy = py(cum);
    const label = `${cum >= 0 ? '+' : ''}$${cum.toFixed(4)}`;

    svg.innerHTML = `
      <defs>
        <linearGradient id="pnlGrad" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="${lineCol}" stop-opacity="0.3"/>
          <stop offset="100%" stop-color="${lineCol}" stop-opacity="0"/>
        </linearGradient>
      </defs>
      <line x1="${pad.l}" y1="${zy}" x2="${W - pad.r}" y2="${zy}" stroke="rgba(255,255,255,0.08)" stroke-width="1" stroke-dasharray="3,3"/>
      <path d="${fill}" fill="url(#pnlGrad)"/>
      <path d="${d}" fill="none" stroke="${lineCol}" stroke-width="1.5"/>
      <circle cx="${px(points.length-1)}" cy="${lastPy}" r="3" fill="${lineCol}"/>
      <text x="${px(points.length-1) + 6}" y="${lastPy + 4}" fill="${lineCol}" font-size="10" font-family="monospace" font-weight="700">${label}</text>
      ${yLabelsSvg}
    `;
}

// ── Strategy Breakdown ─────────────────────────────────────────────────────────
function renderStratBreakdown(breakdown) {
    const el = document.getElementById('strat-breakdown-body');
    if (!el) return;

    const LABELS = {
        MARKET_MAKING:  {label: 'MM (SIMULATED)', color: 'var(--text-dim)'},
        BTC_FAIR_VALUE: {label: 'BTC UP/DOWN',   color: 'var(--amber)'},
        WEATHER_ARB:    {label: 'WEATHER ARB',   color: 'var(--accent)'},
        STRUCTURAL_ARB: {label: 'STRUCTURAL',     color: 'var(--purple)'},
        GABAGOOL:       {label: 'GABAGOOL',       color: 'var(--teal)'},
    };
    // Known strategies first, then any other strategy the server reports, so none is hidden.
    const STRATS = [...Object.keys(LABELS),
        ...Object.keys(breakdown).filter(s => !(s in LABELS)).sort()];

    const allPnLs = STRATS.map(s => Math.abs(Number((breakdown[s] || {}).pnl || 0)));
    const maxAbs = Math.max(...allPnLs, 0.001);

    el.innerHTML = STRATS.map(s => {
        const d  = breakdown[s] || {wins: 0, trades: 0, pnl: '0.00'};
        const pnl = Number(d.pnl || 0);
        const wr  = d.trades > 0 ? Math.round(d.wins / d.trades * 100) : 0;
        const barW = Math.round(Math.abs(pnl) / maxAbs * 100);
        const meta = LABELS[s] || {label: s, color: '#fff'};
        const pnlStr = `${pnl >= 0 ? '+' : ''}$${Math.abs(pnl).toFixed(2)}`;
        const pnlCol = pnl >= 0 ? 'var(--green)' : 'var(--red)';
        return `
          <div class="strat-row">
            <div class="strat-row-name" style="color:${meta.color}">${meta.label}</div>
            <div class="strat-row-bar-wrap">
              <div class="strat-row-bar" style="width:${barW}%;background:${meta.color}"></div>
            </div>
            <div class="strat-row-pnl" style="color:${pnlCol}">${pnlStr}</div>
            <div class="strat-row-meta">${d.trades} trades &nbsp;·&nbsp; ${wr}% WR</div>
          </div>`;
    }).join('');
}

// ── Market Reputation Table ───────────────────────────────────────────────────
function renderReputation(marketPerf) {
    const body = document.getElementById('reputation-body');
    if (!body) return;
    if (!marketPerf || marketPerf.length === 0) {
        body.innerHTML = '<tr><td colspan="6" style="opacity:0.3;text-align:center;padding:12px;">No closed trades yet — learning begins after first exit</td></tr>';
        return;
    }
    body.innerHTML = marketPerf.map(m => {
        const wr = Number(m.winRate || 0);
        const pnl = Number(m.totalPnL || 0);
        const wrCol = wr >= 60 ? 'var(--green)' : wr >= 45 ? 'var(--amber)' : 'var(--red)';
        const pnlCol = pnl >= 0 ? 'var(--green)' : 'var(--red)';
        const mult = Number(m.trades) >= 5
            ? (wr >= 65 ? '1.4×' : wr >= 55 ? '1.2×' : wr <= 25 ? '0.3×' : wr <= 35 ? '0.6×' : '1.0×')
            : '—';
        const cooldown = Number(m.cooldownMin || 0);
        const statusHtml = cooldown > 0
            ? `<span style="color:var(--red);font-weight:700">COOLDOWN ${cooldown}m</span>`
            : Number(m.trades) < 5
                ? `<span style="opacity:0.4">LEARNING</span>`
                : `<span style="color:var(--green)">ACTIVE</span>`;
        const ticker = (m.ticker || '').length > 38 ? m.ticker.substring(0, 35) + '...' : (m.ticker || '');
        return `<tr>
          <td title="${m.ticker}">${ticker}</td>
          <td>${m.trades}</td>
          <td style="color:${wrCol};font-weight:700">${wr.toFixed(0)}%</td>
          <td style="color:${pnlCol}">${pnl >= 0 ? '+' : ''}$${Math.abs(pnl).toFixed(4)}</td>
          <td style="opacity:0.7">${mult}</td>
          <td>${statusHtml}</td>
        </tr>`;
    }).join('');
}

// ── Edge Tracker (per-strategy edge, t statistic, CLV, live gate progress) ────
function renderEdgeStats(stats) {
    const body = document.getElementById('edge-body');
    if (!body) return;
    const setVal = (id, val) => { const el = document.getElementById(id); if (el) el.innerText = val; };
    const gate = stats.edgeGate || {};
    const minTrades = Number(gate.minTrades || 100);
    const minT = Number(gate.minTStat || 2);
    const k = Number(gate.strategiesTested || 1);
    setVal('edge-gate-rule', `${minTrades} TRADES & t ≥ ${minT.toFixed(2)} (${k} TESTED)`);
    setVal('edge-gate-status', (stats.liveGate || '--').replace(/^[A-Z_]+:\s*/, '').toUpperCase());

    const rows = Object.entries(stats.edgeStats || {});
    if (rows.length === 0) {
        body.innerHTML = '<tr><td colspan="9" style="text-align:center; opacity:0.3; padding:25px; font-size:9px; letter-spacing:1px;">NO CLOSED TRADES LOGGED YET</td></tr>';
        return;
    }
    const num = v => (v == null || v === 'N/A') ? null : Number(v);
    const signed = v => v == null ? '—' : `${v >= 0 ? '+' : '-'}$${Math.abs(v).toFixed(4)}`;
    const col = v => v == null ? '' : (v >= 0 ? 'var(--green)' : 'var(--red)');
    body.innerHTML = rows.map(([name, d]) => {
        const n = Number(d.trades || 0);
        const edge = num(d.meanEdge), edgeT = num(d.edgeT), clv = num(d.meanClv), clvT = num(d.clvT);
        const tradePct = Math.min(100, n / minTrades * 100);
        const tCol = edgeT == null ? '' : edgeT >= minT ? 'var(--green)' : edgeT > 0 ? 'var(--amber)' : 'var(--red)';
        const live = d.liveAllowed
            ? '<span style="color:var(--green);font-weight:700">UNLOCKED</span>'
            : '<span style="opacity:0.5">LOCKED</span>';
        return `<tr>
          <td style="font-weight:700">${name.replace(/_/g, ' ')}</td>
          <td>${n}</td>
          <td style="color:${col(edge)}">${signed(edge)}</td>
          <td style="color:${tCol};font-weight:700">${edgeT == null ? '—' : edgeT.toFixed(2)}</td>
          <td style="color:${col(clv)}">${signed(clv)}</td>
          <td>${clvT == null ? '—' : clvT.toFixed(2)}</td>
          <td title="Probabilistic Sharpe: chance the true edge is above zero, corrected for skew and fat tails">${num(d.psr) == null ? '—' : (num(d.psr) * 100).toFixed(1) + '%'}</td>
          <td title="${d.gate || ''}">
            <div class="edge-progress"><div class="edge-progress-bar" style="width:${tradePct.toFixed(0)}%"></div></div>
            <span class="edge-progress-label">${Math.min(n, minTrades)}/${minTrades} · t ${edgeT == null ? '—' : edgeT.toFixed(2)}/${minT.toFixed(2)}</span>
          </td>
          <td>${live}</td>
        </tr>`;
    }).join('');
}

// ── Risk of ruin (losing streaks, drawdown and kill-switch odds by risk per trade) ──
function renderRiskOfRuin(r) {
    const body = document.getElementById('ruin-body');
    if (!body || !r) return;
    const setVal = (id, val) => { const el = document.getElementById(id); if (el) el.innerText = val; };
    const pct = (v, d = 1) => v == null ? '—' : `${(Number(v) * 100).toFixed(d)}%`;
    const usd = v => v == null ? '—' : `$${Number(v).toFixed(2)}`;
    setVal('ruin-cap', `${pct(r.riskCapPct, 0)} = ${usd(r.riskCapUsd)} OF ${usd(r.equity)}`);
    setVal('ruin-minstake', `${usd(r.minStakeAt50Usd)} = ${pct(r.minStakeAt50Pct)} OF EQUITY`);
    setVal('ruin-bankroll', r.bankrollForMinStakeAt50 == null ? '—' : `$${Number(r.bankrollForMinStakeAt50).toFixed(0)}`);
    setVal('ruin-horizon', `NEXT ${r.horizon} TRADES · ${pct(r.drawdownPct, 0)} DD · KILL = ${pct(r.killSwitchPct, 0)} BELOW START`);

    const rows = Object.entries(r.strategies || {});
    if (rows.length === 0) {
        body.innerHTML = '<tr><td colspan="11" style="text-align:center; opacity:0.3; padding:25px; font-size:9px; letter-spacing:1px;">NO CLOSED TRADES LOGGED YET</td></tr>';
        return;
    }
    const riskCol = p => p == null ? '' : p <= 0.05 ? 'var(--green)' : p <= 0.25 ? 'var(--amber)' : 'var(--red)';
    const odds = o => o == null ? '—'
        : `<span style="color:${riskCol(o.pDrawdown)}">DD ${pct(o.pDrawdown)}</span> · <span style="color:${riskCol(o.pKill)};font-weight:700">KILL ${pct(o.pKill)}</span>`;
    body.innerHTML = rows.map(([name, d]) => {
        const label = `<td style="font-weight:700">${name.replace(/_/g, ' ')}</td>`;
        const wl = `${d.avgWinR == null ? '—' : '+' + Number(d.avgWinR).toFixed(2) + 'R'} / ${d.avgLossR == null ? '—' : Number(d.avgLossR).toFixed(2) + 'R'}`;
        if (!d.enough) {
            return `<tr>${label}<td>${pct(d.winRate)}</td><td>${wl}</td><td>${d.longestLosingStreak}</td>
              <td colspan="7" style="opacity:0.4">NEED ${10 - d.trades} MORE CLOSED TRADES TO SIMULATE</td></tr>`;
        }
        const fr = d.fixedRisk || {};
        const needed = d.bankrollNeededForMinStake == null ? '<span style="color:var(--red)">&gt; $2,500</span>'
            : `$${Number(d.bankrollNeededForMinStake).toFixed(0)}`;
        const gridTip = Object.entries(d.minStakeBankrollRuin || {}).map(([b, p]) => `$${b}: ${pct(p)}`).join('  ');
        return `<tr>${label}
          <td>${pct(d.winRate)}</td>
          <td>${wl}</td>
          <td>${d.longestLosingStreak}</td>
          <td>${d.planForStreak} LOSSES</td>
          <td style="color:${riskCol(d.pStreak6)}">${pct(d.pStreak6)}</td>
          <td>${odds(fr['1%'])}</td>
          <td>${odds(fr['2%'])}</td>
          <td>${odds(fr['3%'])}</td>
          <td title="5 shares at this strategy's average price = ${pct(d.minStakePct)} of equity a trade">${pct(d.minStakePct, 0)}: ${odds(d.minStake)}</td>
          <td title="P(kill switch) by starting bankroll, always 5 shares: ${gridTip}">${needed}</td>
        </tr>`;
    }).join('');
}

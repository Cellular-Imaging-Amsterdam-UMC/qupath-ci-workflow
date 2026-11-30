import { NodeEditor, ClassicPreset } from 'rete';

function send(route, body) {
  return fetch(route, {method:'POST', headers:{'Content-Type':'text/plain'}, body});
}
function command(...args) {
  send('command', JSON.stringify(args)).catch(() => { caption.textContent = 'QuPath connection unavailable.'; });
}
const board = document.querySelector('#board');
const caption = document.querySelector('#caption');
const viewport = document.querySelector('#viewport');
const kinds = {
  INPUT: ['Project images', '▤'], DENOISE: ['CI Denoise', '≋'],
  SEGMENTATION: ['CI DL Segmentation', '◈'], ANALYSIS: ['CI Analysis', '▥'],
  DECONVOLVE: ['CI Deconvolve', '◎'], UNMIX: ['CI Spectral Unmixing', '☷'],
  PIXELS: ['CI Pixel Classifier', '▦']
};
const socket = new ClassicPreset.Socket('Image set');
const width = 180;
let model;
let nodes = [];
let edges = [];
let revision = 0;
let linkFrom = null;
let drag = null;

function element(tag, cls, text) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text != null) node.textContent = text;
  return node;
}

function dimensions() {
  const w = Math.max(viewport.clientWidth, ...nodes.map(n => n.x + width + 38));
  const h = Math.max(viewport.clientHeight, ...nodes.map(n => n.y + 170));
  board.style.width = w + 'px';
  board.style.height = h + 'px';
  return [w, h];
}

function drawEdges() {
  const [w,h] = dimensions();
  const canvas = board.querySelector('canvas');
  const ratio = window.devicePixelRatio || 1;
  canvas.width = w * ratio;
  canvas.height = h * ratio;
  canvas.style.width = w + 'px';
  canvas.style.height = h + 'px';
  const c = canvas.getContext('2d');
  c.scale(ratio, ratio);
  c.lineWidth = 2;
  c.strokeStyle = '#49a88f';
  c.fillStyle = '#49a88f';
  for (const edge of edges) {
    const from = nodes.find(n => n.id === edge.source);
    const to = nodes.find(n => n.id === edge.target);
    if (!from || !to) continue;
    const x = from.x + width, y = from.y + 71, dx = to.x, dy = to.y + 71;
    const distance = Math.max(30, Math.abs(dx - x)*0.48);
    c.beginPath();
    c.moveTo(x,y);
    c.bezierCurveTo(x + distance, y, dx - distance, dy, dx, dy);
    c.stroke();
    c.beginPath();
    c.moveTo(dx,dy); c.lineTo(dx-8,dy-4); c.lineTo(dx-8,dy+4); c.closePath(); c.fill();
  }
}

function button(label, action, klass) {
  const node = element('button', klass, label);
  node.type = 'button';
  node.addEventListener('click', e => { e.stopPropagation(); action(); });
  return node;
}

function seconds(value) {
  if (value < 60) return value + 's';
  return Math.floor(value/60) + 'm ' + value%60 + 's';
}

function updateCard(card, node) {
  const status = model.run?.steps?.[node.id];
  const percentage = status ? Math.round(status.fraction * 100) : 0;
  const state = card.querySelector('.state');
  if (status?.state === 'Running') state.textContent = percentage + '%' + (status.etaSeconds >= 0 ? ' · ' + seconds(status.etaSeconds) + ' left' : '');
  else state.textContent = status?.state ?? (node.kind === 'INPUT' || node.configured ? 'Ready' : 'Set parameters');
  card.dataset.state = status?.state || '';
  card.classList.toggle('selected', model.selection === node.id);
  const meter = card.querySelector('progress');
  meter.value = percentage;
  card.title = status?.message || '';
}

function draw() {
  board.replaceChildren(element('canvas'));
  for (const node of nodes) {
    const [label, symbol] = kinds[node.kind] || [node.kind, '▪'];
    const card = element('article', 'node');
    card.dataset.node = node.id;
    card.setAttribute('aria-label', label);
    card.style.left = node.x + 'px';
    card.style.top = node.y + 'px';
    card.addEventListener('click', () => command('select', node.id));
    const head = element('div', 'head');
    const icon = element('span', 'icon', symbol);
    icon.setAttribute('aria-hidden','true');
    head.append(icon, element('strong', '', label));
    const controls = element('div','controls');
    controls.append(button(node.kind === 'INPUT' ? 'Choose images' : 'Settings', () => command('configure', node.id)));
    const state = element('div', 'state');
    state.setAttribute('role','status');
    const meter = element('progress');
    meter.max = 100;
    meter.setAttribute('aria-label', label + ' progress');
    card.append(head, state, meter, controls);
    if (node.kind !== 'ANALYSIS') {
      const out = button('●', () => {
        linkFrom = node.id;
        caption.textContent = 'Select an input socket to connect this image set.';
      }, 'socket out');
      out.setAttribute('aria-label','Use '+label+' image output');
      card.append(out);
    }
    if (node.kind !== 'INPUT') {
      const input = button('●', () => {
        if (linkFrom) { command('wire', linkFrom, node.id); linkFrom = null; caption.textContent = 'Connect an output socket to an input socket.'; }
      }, 'socket in');
      input.setAttribute('aria-label','Connect to '+label+' input');
      card.append(input);
    }
    head.addEventListener('pointerdown', e => {
      if (e.button !== 0 || model.run?.state === 'Running') return;
      head.setPointerCapture(e.pointerId);
      drag = {node, card, x:e.clientX, y:e.clientY, originalX:node.x, originalY:node.y, moved:false};
    });
    head.addEventListener('pointermove', e => {
      if (!drag || drag.node !== node) return;
      const x=e.clientX-drag.x, y=e.clientY-drag.y;
      drag.moved ||= Math.abs(x)+Math.abs(y)>4;
      if (!drag.moved) return;
      node.x=Math.max(0,drag.originalX+x); node.y=Math.max(0,drag.originalY+y);
      card.style.left=node.x+'px'; card.style.top=node.y+'px'; drawEdges();
    });
    function finishDrag() {
      if (!drag || drag.node !== node) return;
      const moved = drag.moved;
      drag = null;
      if (moved) command('move', node.id, node.x, node.y);
    }
    head.addEventListener('pointerup',finishDrag);
    head.addEventListener('pointercancel',finishDrag);
    board.append(card);
    updateCard(card,node);
  }
  drawEdges();
}

const renderWorkflow = async raw => {
  const next = JSON.parse(raw);
  document.documentElement.classList.toggle('light', !next.dark);
  const key = JSON.stringify(next.workflow);
  if (model?.key === key) {
    model = {...next,key};
    for (const card of board.querySelectorAll('.node')) updateCard(card,nodes.find(n=>n.id===card.dataset.node));
    return;
  }
  const stamp = ++revision;
  const rete = new NodeEditor();
  for (const step of next.workflow.steps) {
    const node = new ClassicPreset.Node(kinds[step.kind]?.[0] || step.kind);
    Object.assign(node, { id: step.id, x: step.x, y: step.y, kind: step.kind, configured: step.configured });
    if (step.kind !== 'INPUT') node.addInput('images', new ClassicPreset.Input(socket, 'Images',true));
    if (step.kind !== 'ANALYSIS') node.addOutput('images', new ClassicPreset.Output(socket,'Images',true));
    await rete.addNode(node);
  }
  for (const link of next.workflow.links) {
    await rete.addConnection(new ClassicPreset.Connection(rete.getNode(link.source),'images',rete.getNode(link.target),'images'));
  }
  if (stamp !== revision) return;
  model = {...next,key};
  nodes = rete.getNodes();
  edges = rete.getConnections();
  draw();
  send('rendered', String(nodes.length)).catch(() => {});
};
window.addEventListener('resize', () => { if (model) drawEdges(); });

let last = '';
async function poll() {
  try {
    const response = await fetch('state', {cache:'no-store'});
    if (!response.ok) throw new Error('QuPath connection unavailable');
    const raw = await response.text();
    if (raw !== last) {
      last = raw;
      await renderWorkflow(raw);
    }
  } catch (error) {
    caption.textContent = String(error.message);
  } finally {
    setTimeout(poll, 200);
  }
}
poll();
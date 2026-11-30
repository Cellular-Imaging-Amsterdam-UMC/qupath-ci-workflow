import { NodeEditor, ClassicPreset } from 'rete';

const board = document.querySelector('#board');
const viewport = document.querySelector('#viewport');
const palette = document.querySelector('#palette');
const caption = document.querySelector('#caption');
const kinds = {
  INPUT: ['Project images', 'images'], CALIBRATION: ['Calibration', 'ruler'], DENOISE: ['CI Denoise', 'waves'],
  DECONVOLVE: ['CI Deconvolve', 'lens'], UNMIX: ['CI Spectral Unmixing', 'channels'],
  SEGMENTATION: ['CI DL Segmentation', 'cells'], PIXELS: ['CI Pixel Classifier', 'pixels'],
  OBJECT_CLASSIFIER: ['CI Object Classifier', 'objects'], ANALYSIS: ['CI Analysis', 'analysis'],
  IMAGE_CHECK: ['Image Quality Check', 'check'], IMAGE_PREPARATION: ['Image Preparation', 'crop'],
  EXPORT: ['Export', 'export'], SAVE_RESULTS: ['Save Results', 'report']
};
const ports = {
  IMAGES: ['Images', '#4ab99d'], OBJECTS: ['Annotations & detections', '#aa97e6'], MEASUREMENTS: ['Measurements', '#75b9f1'], RESULTS: ['Results', '#e3b76c']
};
const sockets = Object.fromEntries(Object.entries(ports).map(([key, [label]]) => [key, new ClassicPreset.Socket(label)]));
const width = 219;
let model;
let nodes = [];
let edges = [];
let revision = 0;
let wire = null;
let drag = null;
let last = '';
let paintFrame = 0;

function send(route, body) {
  return fetch(route, { method:'POST', headers:{ 'Content-Type':'text/plain' }, body });
}
function command(...args) {
  send('command', JSON.stringify(args)).catch(() => message('QuPath connection unavailable.'));
}
function message(text) { caption.textContent = text; }

function element(tag, cls, text) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text != null) node.textContent = text;
  return node;
}

function pictogram(kind, size=18) {
  const art=element('canvas','pictogram');
  const dpr=Math.min(window.devicePixelRatio||1,2);
  art.width=size*dpr; art.height=size*dpr;
  art.style.width=size+'px'; art.style.height=size+'px';
  art.setAttribute('aria-hidden','true');
  const g=art.getContext('2d'); g.scale(size*dpr/24,size*dpr/24);
  function line(...points){g.beginPath(); g.moveTo(points[0],points[1]); for(let n=2;n<points.length;n+=2)g.lineTo(points[n],points[n+1]);g.stroke();}
  function circle(x,y,r,fill=false){g.beginPath();g.arc(x,y,r,0,Math.PI*2);fill?g.fill():g.stroke();}
  g.fillStyle='#176d64'; g.beginPath();
  if(g.roundRect)g.roundRect(0,0,24,24,6);else g.rect(0,0,24,24);
  g.fill(); g.fillStyle='#c7f5de'; g.strokeStyle='#c7f5de'; g.lineWidth=1.65;
  g.lineCap='round'; g.lineJoin='round';
  switch(kind){
    case 'trash': line(6,7,18,7);line(9,5,15,5);line(8,9,9,19,15,19,16,9);line(11,10,11,16);line(13,10,13,16);break;
    case 'unlink': line(7,8,5,10,5,14,8,17);line(17,7,19,9,19,13,16,16);line(9,10,15,14);line(15,10,9,14);break;
    case 'bypass': line(5,17,8,17,15,8,19,8);circle(5,17,1.7,true);circle(19,8,1.7,true);line(6,8,9,8);line(15,17,18,17);break;
    case 'settings': line(5,7,19,7);line(5,12,19,12);line(5,17,19,17);circle(9,7,2,true);circle(15,12,2,true);circle(11,17,2,true);break;
    case 'ruler': g.strokeRect(5,8,14,8);[8,11,14,17].forEach((x,i)=>line(x,8,x,10+i%2*2));break;
    case 'waves': line(4,9,8,6,12,10,16,8,20,9);line(4,15,8,12,12,16,16,14,20,15);break;
    case 'lens': circle(12,12,6.5);circle(12,12,3);line(4,12,6,12);line(18,12,20,12);break;
    case 'channels': circle(9,10,4.5);circle(15,10,4.5);circle(12,15,4.5);break;
    case 'cells': circle(8,8,3);circle(16,14,4.5);circle(16,14,1.4,true);circle(7,17,2);break;
    case 'pixels': [6,11,16].forEach(x=>[6,11,16].forEach(y=>g.fillRect(x,y,2.5,2.5)));break;
    case 'check': g.strokeRect(5,5,14,14);line(8,12,11,15,16,9);break;
    case 'crop': line(4,8,16,8,16,20);line(8,4,8,16,20,16);break;
    case 'objects': circle(8,8,3);g.strokeRect(13,5,6,6);line(6,18,9,13,12,18,6,18);circle(16.5,16.5,2.5,true);break;
    case 'export': g.strokeRect(5,12,14,7);line(12,4,12,14);line(9,8,12,5,15,8);break;
    case 'report': line(6,5,15,5,19,9,19,19,6,19,6,5);line(15,5,15,9,19,9);line(9,12,15,12);line(9,15,15,15);break;
    case 'analysis': line(5,5,5,19,19,19);g.fillRect(8,12,2.5,5);g.fillRect(12,8,2.5,9);g.fillRect(16,6,2.5,11);break;
    default: g.strokeRect(5,6,14,12);circle(15.4,9.3,1.3,true);line(6,16,10,12,15,17);break;
  }
  return art;
}

function button(mark, label, action, cls) {
  const node = element('button', cls);
  if (mark && mark !== 'port') {
    const kind = mark === 'Settings' ? 'settings' : mark === 'Choose images' ? 'images' : mark === 'Results' ? 'analysis' : mark;
    node.append(pictogram(kind));
    if (mark === 'Settings' || mark === 'Choose images' || mark === 'Results') node.append(element('span','',mark));
  }
  node.type = 'button';
  node.title = label;
  node.setAttribute('aria-label',label);
  node.addEventListener('pointerdown', event => event.stopPropagation());
  node.addEventListener('click', event => { event.stopPropagation(); action(); });
  return node;
}

function layoutBounds() {
  const w = Math.max(viewport.clientWidth, ...nodes.map(n => n.x + width + 48));
  const h = Math.max(viewport.clientHeight, ...nodes.map(n => n.y + 180));
  board.style.width = w + 'px';
  board.style.height = h + 'px';
  return [w, h];
}
function intrinsic(event) {
  const bounds = board.getBoundingClientRect();
  return {x:event.clientX - bounds.left, y:event.clientY - bounds.top};
}
function pin(node, type, side) {
  return {x: node.x + (side === 'output' ? width : 0), y: node.y + 57 + Math.max(0,Object.keys(side === 'output' ? node.outputs : node.inputs).indexOf(type)) * 26};
}
function curve(context, from, to, color, dashed) {
  const pull = Math.max(38, Math.abs(to.x - from.x) * .5);
  context.strokeStyle = color;
  context.lineWidth = 2;
  context.setLineDash(dashed ? [5,4] : []);
  context.beginPath();
  context.moveTo(from.x,from.y);
  context.bezierCurveTo(from.x + pull,from.y,to.x - pull,to.y,to.x,to.y);
  context.stroke();
  context.setLineDash([]);
}
function drawEdges() {
  const canvas = board.querySelector('.wires');
  if (!canvas) return;
  const [w,h] = drag || wire?.point ? [board.clientWidth,board.clientHeight] : layoutBounds();
  const ratio = Math.min(window.devicePixelRatio || 1, 1.5);
  const pixelW=Math.round(w*ratio), pixelH=Math.round(h*ratio);
  if(canvas.width!==pixelW || canvas.height!==pixelH){
    canvas.width=pixelW; canvas.height=pixelH;
    canvas.style.width=w+'px'; canvas.style.height=h+'px';
  }
  const context = canvas.getContext('2d');
  context.setTransform(ratio,0,0,ratio,0,0);
  context.clearRect(0,0,w,h);
  for (const edge of edges) {
    const from = nodes.find(n => n.id === edge.source);
    const to = nodes.find(n => n.id === edge.target);
    const origin = pin(from,edge.sourceOutput,'output');
    const target = pin(to,edge.targetInput,'input');
    curve(context,origin,target,edge.invalid?'#ea9691':ports[edge.sourceOutput][1],from.bypass||edge.invalid);
    const remove = document.getElementById('edge-' + edge.id);
    if (remove) {
      const x=(origin.x+target.x)/2, y=(origin.y+target.y)/2;
      remove.style.left=x+'px'; remove.style.top=y+'px';
      remove.hidden=nodes.some(node => {
        const card = board.querySelector('[data-node="'+node.id+'"]');
        return card && x+8>node.x && x-8<node.x+width && y+8>node.y && y-8<node.y+card.offsetHeight;
      });
    }
  }
  if (wire?.point) curve(context,pin(wire.from,wire.port,'output'),wire.point,ports[wire.port][1],true);
}
function nextLocation() {
  for (let row = 0; row < 16; row++) {
    const y = viewport.scrollTop + 42 + row*180;
    for (let col = 0; col < 3; col++) {
      const x = viewport.scrollLeft + 30 + col*238;
      if (!nodes.some(node => Math.abs(node.x-x)<width+15 && Math.abs(node.y-y)<150)) return {x,y};
    }
  }
  return {x:viewport.scrollLeft + 30,y:viewport.scrollTop + 42};
}

function compose(kind, point) {
  if (model?.run?.state !== 'Running') command('add',kind,Math.max(0, point.x),Math.max(0,point.y));
}
for (const [kind,[label,mark]] of Object.entries(kinds)) {
  if (kind === 'INPUT') continue;
  const add = button('', 'Add ' + label, () => compose(kind,nextLocation()), 'palette-card');
  add.draggable = true;
  add.append(pictogram(mark,24),element('span','',label));
  add.addEventListener('dragstart', event => { event.dataTransfer.setData('text/plain',kind); event.dataTransfer.effectAllowed='copy'; });
  palette.append(add);
}
viewport.addEventListener('dragover',event => { event.preventDefault(); event.dataTransfer.dropEffect='copy'; });
viewport.addEventListener('drop',event => { event.preventDefault(); const kind=event.dataTransfer.getData('text/plain'); if (kind in kinds && kind !== 'INPUT') compose(kind,intrinsic(event)); });

function labelStatus(node) {
  const current = model.run?.steps?.[node.id];
  const percent = Math.round((current?.fraction || 0)*100);
  const format = seconds => seconds < 60 ? seconds+'s' : Math.floor(seconds/60)+'m '+seconds%60+'s';
  if (current?.state === 'Running') return percent+'%' + (current.etaSeconds >= 0 ? ' · '+format(current.etaSeconds)+' left' : '');
  if (current?.state === 'Failed' || current?.state === 'Skipped') return current.message;
  if (current?.state === 'Done' && ['IMAGE_CHECK','EXPORT','OBJECT_CLASSIFIER','SAVE_RESULTS'].includes(node.kind)) return current.message;
  if (current) return current.state;
  if (node.bypass) return 'Bypassed';
  if (node.kind === 'INPUT') return model.imageCount ? model.imageCount+' selected' : 'Choose images';
  if (node.issues.length) return node.issues[0].level === 'error' ? 'Check inputs' : 'Review order';
  return node.configured ? 'Ready' : 'Set parameters';
}
function update(card,node) {
  const current = model.run?.steps?.[node.id];
  const label=card.querySelector('.state');
  label.textContent=labelStatus(node);
  label.setAttribute('aria-label',[label.textContent,...node.issues.map(issue=>issue.message)].join('. '));
  card.querySelector('progress').value = Math.round((current?.fraction || 0)*100);
  card.classList.toggle('selected',model.selection === node.id);
  card.classList.toggle('is-bypassed',node.bypass);
  card.dataset.quality = current?.state === 'Failed' ? 'error' : node.issues.some(i => i.level === 'error') ? 'error' : node.issues.length ? 'warning' : '';
  card.title = [current?.message, ...node.issues.map(i=>i.message)].filter(Boolean).join('\n');
  for (const control of card.querySelectorAll('button')) control.disabled = model.run?.state === 'Running';
  const results = card.querySelector('.results');
  if (results) {
    const available = model.run?.results?.includes(node.id) === true;
    results.disabled = !available;
    results.title = available ? 'Open the script results' : 'Run the analysis step to see its script results';
  }
}
function updateStatus() {
  const errors = nodes.flatMap(node=>node.issues).filter(issue=>issue.level==='error').length;
  const warnings = nodes.flatMap(node=>node.issues).filter(issue=>issue.level==='warning').length;
  const check = document.querySelector('#check');
  check.textContent = errors ? errors+' to fix' : warnings ? warnings+' to review' : 'Connections valid';
  check.dataset.quality = errors ? 'error' : warnings ? 'warning' : '';
}
function beginWire(node,port,point) {
  wire={from:node,port,point};
  board.dataset.wiring = port;
  message('Connect ' + ports[port][0].toLowerCase() + ' to an input of the same type.');
  drawEdges();
}
function clearWire() {
  wire=null;
  delete board.dataset.wiring;
  message('Drag between ports of the same type, or select an output and then an input.');
  drawEdges();
}
function finishWire(node,port) {
  if (wire && wire.from !== node && wire.port === port) command('wire',wire.from.id,node.id,port);
  else if (wire) { clearWire(); message('Choose an input of the same type on another step.'); return; }
  clearWire();
}
function makePort(node,type,side,index) {
  const name = ports[type][0];
  const port = element('div','port '+side);
  port.style.top = (45 + index*26)+'px';
  port.dataset.type = type;
  const hit = button('port',(side === 'input' ? 'Connect ' : 'Use ')+name.toLowerCase()+' · '+node.label,
    () => side==='input' ? finishWire(node,type) : beginWire(node,type), 'socket');
  hit.dataset.step=node.id;
  hit.dataset.port=type;
  hit.dataset.side=side;
  if (side==='output') hit.addEventListener('pointerdown',event => {
    if (event.button===0) { event.preventDefault(); beginWire(node,type,intrinsic(event)); }
  });
  const label = element('span','port-name',name);
  port.append(...(side==='input' ? [hit,label] : [label,hit]));
  return port;
}
function paint() {
  if (paintFrame) return;
  paintFrame=requestAnimationFrame(()=>{paintFrame=0;drawEdges();});
}
viewport.addEventListener('pointermove',event => {
  if (wire?.point) { wire.point=intrinsic(event); paint(); }
  if (!drag) return;
  const x = Math.max(0,drag.x + event.clientX - drag.cx);
  const y = Math.max(0,drag.y + event.clientY - drag.cy);
  if (Math.abs(x-drag.x)+Math.abs(y-drag.y)<4 && !drag.moved) return;
  drag.moved=true;
  Object.assign(drag.node,{x,y});
  drag.card.style.transform='translate('+x+'px,'+y+'px)';
  paint();
});
viewport.addEventListener('pointerup',event => {
  if (drag) {
    const {node,moved}=drag;
    drag=null;
    if (moved) command('move',node.id,node.x,node.y);
    paint();
  }
  if (wire?.point) {
    const hit = event.target.closest('.socket');
    if (hit?.dataset.side==='input') finishWire(nodes.find(n=>n.id===hit.dataset.step),hit.dataset.port);
    else { wire.point=null; drawEdges(); }
  }
});
viewport.addEventListener('pointercancel',()=>{ drag=null; if(wire)clearWire(); });
document.addEventListener('keydown',event=>{if(event.key==='Escape' && wire) clearWire();});

function draw() {
  board.replaceChildren(element('canvas','wires'));
  for (const node of nodes) {
    const [label,mark] = kinds[node.kind];
    const card = element('article','node');
    card.dataset.node=node.id;
    card.setAttribute('aria-label',label);
    card.style.transform='translate('+node.x+'px,'+node.y+'px)';
    card.addEventListener('click',()=>command('select',node.id));
    const head=element('div','head');
    head.append(pictogram(mark,25),element('strong','',label));
    if (node.kind !== 'INPUT') {
      const actions=element('span','node-actions');
      if(node.canBypass) actions.append(button('bypass',node.bypass?'Enable step':'Bypass step',()=>command('bypass',node.id),'icon-btn'));
      actions.append(button('trash','Remove step',()=>command('remove',node.id),'icon-btn remove'));
      head.append(actions);
    }
    head.addEventListener('pointerdown',event=>{
      if(event.button!==0 || model.run?.state==='Running') return;
      event.preventDefault();
      head.setPointerCapture(event.pointerId);
      drag={node,card,x:node.x,y:node.y,cx:event.clientX,cy:event.clientY,moved:false};
    });
    card.append(head);
    Object.keys(node.inputs).forEach((type,index)=>card.append(makePort(node,type,'input',index)));
    Object.keys(node.outputs).forEach((type,index)=>card.append(makePort(node,type,'output',index)));
    const foot=element('div','node-footer');
    foot.style.marginTop = (Math.max(Object.keys(node.inputs).length,Object.keys(node.outputs).length)*26+5)+'px';
    const state=element('span','state');
    state.setAttribute('role','status');
    state.addEventListener('click',()=>{ if(node.issues.length)message(node.issues.map(issue=>issue.message).join(' ')); });
    const labelSettings=node.kind==='INPUT'?'Choose images':'Settings';
    const settings=button(labelSettings,labelSettings+' · '+label,()=>command('configure',node.id),'settings');
    if (node.kind === 'ANALYSIS') {
      const actions = element('div','result-actions');
      actions.append(settings, button('Results','Open script results · '+label,
              ()=>command('results',node.id),'settings results'));
      foot.classList.add('analysis-footer');
      foot.append(state, actions);
    } else foot.append(state,settings);
    const meter=element('progress');
    meter.max=100;
    meter.setAttribute('aria-label',label+' progress');
    card.append(foot,meter);
    update(card,node);
    board.append(card);
  }
  for (const edge of edges) {
    const drop=button('unlink','Remove '+ports[edge.sourceOutput][0].toLowerCase()+' connection',
      ()=>command('unwire',edge.source,edge.target,edge.sourceOutput),'unlink');
    drop.id='edge-'+edge.id;
    drop.disabled=model.run?.state==='Running';
    board.append(drop);
  }
  updateStatus();
  drawEdges();
}

async function render(raw) {
  const next=JSON.parse(raw);
  if(!next.workflow)return;
  document.documentElement.classList.toggle('light',!next.dark);
  const key=JSON.stringify(next.workflow);
  if(model?.key===key) {
    model={...next,key};
    for(const card of board.querySelectorAll('.node'))update(card,nodes.find(n=>n.id===card.dataset.node));
    for(const drop of board.querySelectorAll('.unlink'))drop.disabled=model.run?.state==='Running';
    return;
  }
  const version=++revision;
  const rete=new NodeEditor();
  for(const step of next.workflow.steps) {
    const node=new ClassicPreset.Node(kinds[step.kind][0]);
    const {inputs,outputs,...fields}=step;
    Object.assign(node,fields);
    for(const type of inputs) node.addInput(type,new ClassicPreset.Input(sockets[type],ports[type][0],true));
    for(const type of outputs) node.addOutput(type,new ClassicPreset.Output(sockets[type],ports[type][0],true));
    await rete.addNode(node);
  }
  const invalidLinks=[];
  for(const link of next.workflow.links) {
    const type=link.port || 'IMAGES';
    const source = rete.getNode(link.source), target = rete.getNode(link.target);
    if(source.outputs[type] && target.inputs[type])
      await rete.addConnection(new ClassicPreset.Connection(source,type,target,type));
    else invalidLinks.push({id:'legacy-'+invalidLinks.length,source:source.id,target:target.id,sourceOutput:type,targetInput:type,invalid:true});
  }
  if(version!==revision)return;
  wire=null;
  delete board.dataset.wiring;
  model={...next,key};
  nodes=rete.getNodes();
  edges=[...rete.getConnections(), ...invalidLinks];
  draw();
  send('rendered',String(nodes.length)).catch(()=>{});
}
window.addEventListener('resize',drawEdges);
async function poll() {
  try{
    const response=await fetch('state',{cache:'no-store'});
    if(!response.ok)throw new Error('QuPath connection unavailable');
    const raw=await response.text();
    if(raw!==last){await render(raw);last=raw;}
  }catch(error){message(String(error.message));}
  finally{setTimeout(poll,200);}
}
poll();

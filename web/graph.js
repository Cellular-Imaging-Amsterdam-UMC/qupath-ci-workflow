import { NodeEditor, ClassicPreset } from 'rete';
import {rectangle, inRectangle, translation, shiftPoints, pastePosition} from './selection.mjs';
import {arrangeGraph, sizeFor, routeConnections, routeVia, clearRoute, curvePull, resizeBox, snap} from './arrange.mjs';
import {visibleLinks, visiblePorts, visualType, dataLines, accepts} from './data-ports.mjs';
import stepIcons from './step-icons.json';

const board = document.querySelector('#board');
const viewport = document.querySelector('#viewport');
const surface = document.querySelector('#surface');
const zoomIn = document.querySelector('#zoom-in');
const zoomOut = document.querySelector('#zoom-out');
const zoomReset = document.querySelector('#zoom-reset');
const minZoom = 0.1;
const maxZoom = 3;
const snapGrid = document.querySelector('#snap-grid');
function coord(v,min=0) {
  return snapGrid.checked ? snap(v,min) : Math.max(min,Math.min(8000,v));
}
snapGrid.addEventListener('change',()=>{
  board.classList.toggle('snap-grid-on',snapGrid.checked);
  updateGrid();
  paint();
  if (!snapGrid.checked || !model || running() || model.historical) return;
  const aligned=nodes.map(n=>[n.id,coord(n.x,12),coord(n.y)]);
  command('snap',aligned);
});
let zoom = 1;
let autoFit = true;
let resizing;
function scheduleFit(){
  clearTimeout(resizing);
  resizing=setTimeout(()=>{
    if (autoFit && nodes.length && !drag && !wire && !pan && !marquee && viewport.clientHeight>0) fitGraph();
  },100);
}
let pan = null, marquee=null, spaceHeld=false;
const palette = document.querySelector('#palette');
const caption = document.querySelector('#caption');
const kinds = {
  INPUT: ['Project images', 'images'], HCS_PLATE: ['HCS Plate', 'pixels'],
  CALIBRATION: ['Calibration', 'ruler'], IMAGE_CHECK: ['Image Quality Check', 'check'],
  HCS_PLATE_QUALITY: ['HCS Plate Quality', 'check'], IMAGE_PREPARATION: ['Image Preparation', 'crop'],
  DRIFT_CORRECTION: ['CI Drift Correction', 'drift'],
  UNMIX: ['CI Spectral Unmixing', 'channels'], DENOISE: ['CI Denoise', 'waves'],
  DECONVOLVE: ['CI Deconvolve', 'lens'],
  CHANNEL_THRESHOLD: ['Single Channel Threshold', 'pixels'], PIXELS: ['CI Pixel Classifier', 'pixels'], SEGMENTATION: ['CI DL Segmentation', 'cells'],
  SPOT_DETECTION: ['Spot Detection', 'lens'], WATERSHED: ['Watershed Cell Detection', 'cells'],
  OBJECT_CLASSIFIER: ['CI Object Classifier', 'objects'], FILTER_OBJECTS: ['Filter and Label Objects', 'filter'],
  SPOT_TRACKING: ['Spot Tracking', 'tracks'], TRACKASTRA: ['CI Trackastra', 'tracks'],
  MEASURE_FRAMES: ['Measure Frames', 'frames'],
  MEASURE_OBJECTS: ['Measurements', 'ruler'], EXTRA_MEASUREMENTS: ['Extra Measurements', 'spatial'],
  GROOVY: ['QuPath Script', 'script'],
  CONFLUENCE: ['CI Confluence', 'pixels'], INTERACTIVE_ANALYSIS: ['Interactive Analysis', 'analysis'],
  COMPARE_SEGMENTATIONS: ['Compare Segmentations', 'compare'],
  PLATE_ANALYSIS: ['Plate Analysis', 'plateAnalysis'], TRACK_ANALYSIS: ['Track Analysis', 'trackAnalysis'],
  ANALYSIS: ['CI Analysis', 'analysis'],
  EXPORT: ['Export', 'export'], SAVE_RESULTS: ['Save Results', 'report'], OMERO_RESULTS: ['Send to OMERO', 'export']
};
const ports = {
  DATA: ['Data', '#63c9ba'],
  IMAGES: ['Images', '#4ab99d'], OBJECTS: ['Annotations & detections', '#aa97e6'], MEASUREMENTS: ['Measurements', '#75b9f1'], RESULTS: ['Results', '#e3b76c']
};
const sockets = Object.fromEntries(Object.entries(ports).map(([key, [label]]) => [key, new ClassicPreset.Socket(label)]));
const width = 219;
const arrangeMargin = 24;
let model;
let nodes = [];
let edges = [];
let revision = 0;
let wire = null;
let drag = null;
let stateRevision = null;
let paintFrame = 0;
let paletteKey;

function send(route, body) {
  return fetch(route, { method:'POST', headers:{ 'Content-Type':'text/plain' }, body });
}
let faultSent=false;
function reportFault(){
  if(faultSent)return;
  faultSent=true;
  send('command',JSON.stringify(['editor-fault'])).catch(()=>{});
  setTimeout(()=>{faultSent=false;},30000);
}
window.addEventListener('error',event=>{if(event.error)reportFault();});
window.addEventListener('unhandledrejection',reportFault);
function command(...args) {
  return send('command', JSON.stringify(args)).catch(() => message('QuPath connection unavailable.'));
}
let hideMessage;
function message(text) {
  clearTimeout(hideMessage);
  caption.textContent=caption.title=text;
  caption.parentElement.classList.toggle('has-message',!!text);
  if(text && !wire)hideMessage=setTimeout(()=>message(''),6000);
}

function element(tag, cls, text) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text != null) node.textContent = text;
  return node;
}

function pictogram(kind, size=18) {
  // Static artwork survives WebView surface resets without redrawing each control.
  const icon=element('img','pictogram');
  const svg=Object.hasOwn(stepIcons,kind) ? stepIcons[kind] : stepIcons.images;
  icon.src='data:image/svg+xml,'+encodeURIComponent(svg);
  icon.width=size; icon.height=size;
  icon.alt='';
  icon.setAttribute('aria-hidden','true');
  return icon;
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

function cardHeights() {
  return new Map(Array.from(board.querySelectorAll('.node'), card => [card.dataset.node, card.offsetHeight]));
}
function contentSize(heights) {
  return {
    w: Math.max(1, ...nodes.filter(n=>!n.parentBlock).map(node => node.x + cardWidth(node) + arrangeMargin),...edges.flatMap(e=>e.points.map(p=>p.x+24))),
    h: Math.max(1, ...nodes.filter(n=>!n.parentBlock).map(node => node.y + heights.get(node.id) + arrangeMargin),...edges.flatMap(e=>e.points.map(p=>p.y+24)))
  };
}
// WebKit otherwise paints a gradient and allocates an offscreen surface per grid dot.
let gridColor;
function updateGrid(){
  const color=getComputedStyle(board).getPropertyValue('--dot').trim();
  if(color===gridColor)return;
  gridColor=color;
  let dots='';
  for(let y=10;y<200;y+=20)for(let x=10;x<200;x+=20)dots+='<circle cx="'+x+'" cy="'+y+'" r="1"/>';
  const svg='<svg xmlns="http://www.w3.org/2000/svg" width="200" height="200" fill="'+color+'">'+dots+'</svg>';
  board.style.backgroundImage='url("data:image/svg+xml,'+encodeURIComponent(svg)+'")';
}
function layoutBounds(heights) {
  const size = contentSize(heights);
  const w = Math.max(viewport.clientWidth, Math.ceil(size.w * zoom));
  const h = Math.max(viewport.clientHeight, Math.ceil(size.h * zoom));
  surface.style.width = w + 'px';
  surface.style.height = h + 'px';
  board.style.width = w / zoom + 'px';
  board.style.height = h / zoom + 'px';
}
function intrinsic(event) {
  const bounds = board.getBoundingClientRect();
  return {x:(event.clientX - bounds.left) / zoom, y:(event.clientY - bounds.top) / zoom};
}
function setZoom(value, x = viewport.clientWidth / 2, y = viewport.clientHeight / 2) {
  if (drag || wire?.point || pan || marquee) return;
  if(shaping)return;
  const previous = zoom;
  zoom = Math.max(minZoom, Math.min(maxZoom, Math.round(value * 1000) / 1000));
  const left = (viewport.scrollLeft + x) * zoom / previous - x;
  const top = (viewport.scrollTop + y) * zoom / previous - y;
  board.style.transform = 'scale(' + zoom + ')';
  schedulePlotSizes();
  board.style.setProperty('--port-scale', Math.max(1, Math.min(1.38, 1 / zoom)));
  board.classList.toggle('compact', zoom < 0.72);
  board.classList.toggle('overview', zoom < 0.55);
  zoomReset.textContent = Math.round(100 * zoom) + '%';
  zoomIn.disabled = zoom >= maxZoom;
  zoomOut.disabled = zoom <= minZoom;
  layoutBounds(cardHeights());
  viewport.scrollLeft = left;
  viewport.scrollTop = top;
  drawEdges();
}
function fitGraph() {
  autoFit=true;
  const size = contentSize(cardHeights());
  setZoom(Math.min(1, (viewport.offsetWidth - 16) / size.w, (viewport.offsetHeight - 16) / size.h), 0, 0);
  viewport.scrollLeft = viewport.scrollTop = 0;
  paint();
}
for(const control of [zoomIn,zoomOut,zoomReset])control.addEventListener('click',()=>autoFit=false);
zoomIn.addEventListener('click', () => setZoom(zoom * 1.2));
zoomOut.addEventListener('click', () => setZoom(zoom / 1.2));
zoomReset.addEventListener('click', () => setZoom(1));
document.querySelector('#zoom-fit').addEventListener('click', fitGraph);
viewport.addEventListener('wheel', event => {
  const table=event.target.closest('.metrics,.preview-error');
  if (!event.deltaY || event.shiftKey || table && table.scrollHeight>table.clientHeight) return;
  event.preventDefault();
  const bounds = viewport.getBoundingClientRect();
  autoFit=false;
  setZoom(zoom * (event.deltaY < 0 ? 1.12 : 1 / 1.12), event.clientX - bounds.left, event.clientY - bounds.top);
}, {passive:false});
function typing(event) {
  return event.target?.isContentEditable || ['INPUT','TEXTAREA','SELECT'].includes(event.target?.tagName);
}
function panMode(on){
  spaceHeld=on;
  viewport.classList.toggle('can-pan',on);
}
document.addEventListener('keydown',e=>{
  if(e.code==='Space' && !typing(e)){
    if(!e.target.closest?.('button'))e.preventDefault();
    panMode(true);
  }
});
document.addEventListener('keyup',e=>{if(e.code==='Space')panMode(false);});
function finishCanvas(cancel=false){
  if(marquee){
    if(cancel)selectSteps(marquee.keepBefore);
    marquee.box.remove();
    marquee=null;
  }
  pan=null;
  viewport.classList.remove('panning');
}
viewport.addEventListener('pointerdown',event=>{
  if(!model || wire || drag || shaping || pan || marquee || ![0,1].includes(event.button))return;
  const background=event.target===board || event.target===surface;
  const panning=event.button===1 || spaceHeld;
  if(!background && !panning)return;
  if(panning && event.target.closest('button,input,select,textarea'))return;
  event.preventDefault();
  event.stopPropagation();
  viewport.setPointerCapture(event.pointerId);
  if(panning || running() || model.historical){
    if(spaceHeld && document.activeElement?.matches('button'))document.activeElement.blur();
    pan={x:event.clientX,y:event.clientY,left:viewport.scrollLeft,top:viewport.scrollTop};
    viewport.classList.add('panning');
    return;
  }
  viewport.focus({preventScroll:true});
  const box=element('div','selection-rect');
  box.hidden=true;
  const keep=event.ctrlKey||event.metaKey?new Set(picked):new Set();
  marquee={start:intrinsic(event),box,keep,keepBefore:new Set(picked),cards:visibleCards(cardHeights())};
  board.append(box);
  selectSteps(keep);
},true);
function moveMarquee(event){
  const {start,box,cards,keep}=marquee;
  const r=rectangle(start,intrinsic(event));
  if(box.hidden && Math.hypot(r.w,r.h)*zoom<4)return;
  box.hidden=false;
  place(box,r);
  box.style.width=r.w+'px';box.style.height=r.h+'px';
  selectSteps(inRectangle(r,cards,keep));
}
viewport.addEventListener('lostpointercapture',event=>{
  if(event.target===viewport)finishCanvas(true);
});
viewport.addEventListener('scroll', paint);
function pinKey(id, side, type) {
  return id + '/' + side + '/' + type;
}
function pinPositions() {
  const origin = board.getBoundingClientRect();
  return new Map(Array.from(board.querySelectorAll('.socket'), socket => {
    const {step, side, port} = socket.dataset;
    const rect = socket.getBoundingClientRect();
    return [pinKey(step, side, port), {x:(rect.left + rect.width / 2 - origin.left) / zoom,
      y:(rect.top + rect.height / 2 - origin.top) / zoom}];
  }));
}
function pin(pins, node, type, side) {
  // An old link can refer to a socket this step no longer has.
  return pins.get(pinKey(node.id, side, type)) ?? {
    x:node.x + (side === 'output' ? width : 0), y:node.y + 54
  };
}
// A retained SVG path needs no full-window canvas texture or GPU-to-CPU readback.
const svgNS='http://www.w3.org/2000/svg';
function wireLayer(){
  const layer=document.createElementNS(svgNS,'svg');
  layer.setAttribute('class','wires');
  layer.setAttribute('aria-hidden','true');
  layer.setAttribute('fill','none');
  return layer;
}
function stroke(layer,d,color,width,dashed=false){
  const index=layer.used++;
  let path=layer.children[index];
  if(!path){
    path=document.createElementNS(svgNS,'path');
    layer.append(path);
  }
  const set=(key,value)=>{if(path.getAttribute(key)!==String(value))path.setAttribute(key,value);};
  set('d',d);
  set('stroke',color);
  set('stroke-width',width);
  set('stroke-dasharray',dashed?'5 4':'none');
}
function curve(layer,from,to,color,dashed,trace=null,maxWidth=16){
  let d='M'+from.x+' '+from.y;
  if(trace && !trace.length)trace.push(from);
  if (Math.abs(to.x-from.x)<0.5 || Math.abs(to.y-from.y)<0.5) {
    d+=' L'+to.x+' '+to.y;
  } else {
    const dx = to.x - from.x;
    const pull = curvePull(dx);
    d+=' C'+[from.x+pull,from.y,to.x-pull,to.y,to.x,to.y].join(' ');
    if(trace){
      const samples=Math.min(64,Math.max(8,Math.ceil(Math.hypot(dx,to.y-from.y)/28)));
      for(let i=1;i<samples;i++){
        const t=i/samples,u=1-t;
        trace.push({x:from.x+3*u*u*t*pull+3*u*t*t*(dx-pull)+t*t*t*dx,
                    y:from.y+(to.y-from.y)*t*t*(3-2*t)});
      }
    }
  }
  if(trace)trace.push(to);
  stroke(layer,d,color,Math.min(maxWidth,Math.max(2,1.6/zoom)),dashed);
}
// Use the card border, not the inner half pixel of the socket. Keep bends
// horizontal at fractional zoom and when a warning changes the border width.
function connectionGeometry(edge,pins) {
  const from=edge.from.parentBlock||edge.from,to=edge.to.parentBlock||edge.to;
  return {from:from.id,to:to.id,key:routeKey(edge),
    outY:Math.round(pin(pins,edge.from,edge.sourceOutput,'output').y-from.y),
    inY:Math.round(pin(pins,edge.to,edge.targetInput,'input').y-to.y)};
}

function routeControls(edge) {
  if(edge.handles?.length===edge.anchors.length && edge.spanCount===edge.points.length)return;
  edge.spanCount=edge.points.length;
  for(const handle of [...(edge.handles||[]),...(edge.plus||[])])handle.remove();
  edge.handles=edge.anchors.map((p,i)=>routePin(edge,i,false));
  edge.plus=edge.points.length>=20?[]:Array.from({length:edge.points.length+1},(_,i)=>routePin(edge,i,true));
  for (const handle of [...edge.handles,...edge.plus])handle.disabled=running();
}

// Status text, preview controls and collapsed groups can change the obstacles
// after routing. Repair the visible path only. Never write on load, zoom or run.
function visibleCards(heights) {
  return nodes.filter(n=>!n.parentBlock).map(n=>({id:n.id,x:n.x,y:n.y,w:cardWidth(n),h:heights.get(n.id),bypass:n.bypass}));
}
function visibleRoutes(heights,pins) {
  const cards=visibleCards(heights);
  const byId=new Map(cards.map(c=>[c.id,c]));
  const geometry=JSON.stringify(cards);
  const retry=[];
  function prepare(e,link){
    routeControls(e);
    // Keep an overview stroke inside a narrow corridor. Check at most once
    // per change in geometry, even when panning continuously.
    e.maxWidth=clearRoute(e.origin,e.targetPoint,e.points,cards,link.from,link.to,8)?16:2;
    // The short forks leading to fan-out grips are also part of the drawing.
    for(const [i,p] of [e.origin,e.targetPoint].entries()){
      const grip=e.ends[i],bend=i?e.points.at(-1):e.points[0];
      // The first bend in a narrow lane can sit directly on a reconnect diamond.
      // Keep both handles accessible, even on a vertical column of cards.
      let offset=grip.offset;
      if(bend && Math.abs(Math.abs(bend.x-p.x)-17)<13 && Math.abs(bend.y-p.y-offset)<13){
        const neighbor=i?e.points.at(-2):e.points[1];
        offset=offset?Math.sign(offset)*19:neighbor?.y<p.y?16:-16;
      }
      grip.drawOffset=offset;
      const y=p.y+offset;
      let room=17;
      for(const c of cards){
        if(c.id===(i?link.to:link.from) || c.y>Math.max(p.y,y)+1 || c.y+c.h<Math.min(p.y,y)-1)continue;
        if(i?c.x<p.x:c.x+c.w>p.x)room=Math.min(room,(i?p.x-c.x-c.w:c.x-p.x)-1);
      }
      grip.reach=Math.max(0,room);
    }
  }
  for(const e of edges){
    const link=connectionGeometry(e,pins),from=byId.get(link.from),to=byId.get(link.to);
    e.origin={x:from.x+from.w,y:from.y+link.outY};
    e.targetPoint={x:to.x,y:to.y+link.inY};
    if(shaping?.edge===e || wire?.edge===e)continue;
    const key=geometry+':'+link.outY+':'+link.inY;
    if(e.lastGeometry===key)continue;
    e.lastGeometry=key;
    e.blocked=false;
    // Keep saved anchors when controls or status text change the obstacle geometry.
    // Only fall back to a fresh automatic path when a bend itself is unreachable.
    const manual=e.savedPoints.length ? routeVia(e.origin,e.targetPoint,e.savedPoints,cards,link.from,link.to) : null;
    if(manual){
      e.anchors=e.savedPoints;
      e.points=manual;
      prepare(e,link);
    }else retry.push({edge:e,link});
  }
  if(retry.length){
    const {routes}=routeConnections(cards,retry.map(r=>r.link));
    for(const {edge,link} of retry){
      edge.blocked=!routes[link.key];
      edge.points=routes[link.key]||[];
      edge.anchors=edge.points;
      prepare(edge,link);
    }
  }
}

function drawEdges() {
  const canvas = board.querySelector('.wires');
  if (!canvas) return;
  const heights = cardHeights();
  visibleRoutes(heights,pinPositions());
  layoutBounds(heights);
  // Coordinates use board units, including at fractional zoom. Reuse unchanged paths.
  canvas.used=0;
  for (const edge of edges) {
    const {from,origin,targetPoint:target}=edge;
    const hidden=edge.blocked && wire?.edge!==edge;
    for(const handle of [...edge.plus,...edge.handles])handle.hidden=hidden;
    const remove=document.getElementById('edge-'+edge.id);
    if(remove)remove.hidden=hidden;
    if(hidden){
      // An occluded socket has no clear exit. Keep the link selectable
      // and identify both endpoints instead of drawing through a step.
      edge.trace=[];
      edge.badge.hidden=true;
      for(const [i,p] of [origin,target].entries()){
        const h=edge.ends[i];
        h.classList.add('blocked');
        h.title='No clear path · separate the steps · '+edge.source+' → '+edge.target;
        place(h,{x:p.x+(i?-17:17),y:p.y+h.offset});
      }
      continue;
    }
    if(edge.ends){
      for(const [i,p] of [origin,target].entries()){
        const h=edge.ends[i];
        if(h.classList.contains('blocked')){
          h.classList.remove('blocked');
          h.title=h.normalTitle;
        }
        const dy=h.drawOffset;
        const x=p.x+(i?-h.reach:h.reach);
        place(h,{x,y:p.y+dy});
        if(dy && h.reach){
          stroke(canvas,'M'+p.x+' '+p.y+' L'+x+' '+(p.y+dy),edge.color,1.5);
        }
      }
    }
    const bends=shaping?.edge===edge && shaping.path ? shaping.path : edge.points;
    const path=[wire?.edge===edge && wire.side==='output'?wire.point:origin,...bends,
      wire?.edge===edge && wire.side==='input'?wire.point:target];
    const mids=[];
    edge.trace=[];
    for(let i=1;i<path.length;i++){
      const a=path[i-1],b=path[i];
      curve(canvas,a,b,edge.color,from.bypass||edge.invalid||wire?.edge===edge,edge.trace,edge.maxWidth);
      const mid={x:(a.x+b.x)/2,y:(a.y+b.y)/2};
      mids.push(mid);
      if(shaping?.edge!==edge){
        if(edge.plus?.[i-1])place(edge.plus[i-1],mid);
        // The extra corners of a detour are temporary. Only user anchors
        // get solid handles and persist in a manually edited route.
        const anchor=edge.anchors.indexOf(b);
        if(anchor>=0)place(edge.handles[anchor],b);
      }
    }
    placeBadge(edge,heights);
    if (remove) {
      const x=mids[0].x+15, y=mids[0].y;
      remove.style.left=x+'px'; remove.style.top=y+'px';
      remove.hidden=edge.points.some(p=>Math.hypot(p.x-x,p.y-y)<15) || nodes.some(node => {
        return !node.parentBlock && x+8>node.x && x-8<node.x+cardWidth(node) && y+8>node.y && y-8<node.y+heights.get(node.id);
      });
    }
  }
  if (wire?.point && !wire.edge) curve(canvas,pin(pins,wire.from,wire.port,'output'),wire.point,ports[wire.port][1],true);
  while(canvas.childElementCount>canvas.used)canvas.lastElementChild.remove();
}
function arrange({detail:options}) {
  if (!model || running() || model.historical || drag || shaping || marquee) return;
  const byId=new Map(nodes.map(n=>[n.id,n]));
  const ordered=model.arrangeOrder.map(id=>byId.get(id)).filter(n=>n&&!n.parentBlock);
  if (!ordered.length) return;
  const elements=new Map([...board.querySelectorAll('.node')].map(el=>[el.dataset.node,el]));
  const sizes={},restore=[];
  function set(el,key,value){
    if (!el)return;
    const before=el.style[key];
    restore.push(()=>el.style[key]=before);
    el.style[key]=value;
  }
  try{
    // Measure real text wrapping, port heights and preview controls at the proposed size.
    // Restore the DOM immediately. Java commits positions, sizes, groups and routes together.
    if(!options.routesOnly && options.resize)for(const n of ordered)if(!n.fold){
      const el=elements.get(n.id),box=sizeFor(boxFor(n));
      sizes[n.id]=box;
      set(el,'width',box.width+'px');
      set(el.querySelector('.preview-frame'),'height',previewHeight(box));
      set(el.querySelector('.extension-space'),'height',box.extra+'px');
    }
    const pins=pinPositions();
    const cards=ordered.map(n=>{
      const el=elements.get(n.id);
      return {id:n.id,x:n.x,y:n.y,w:el.offsetWidth,h:el.offsetHeight};
    });
    const connections=edges.map(e=>connectionGeometry(e,pins));
    if (options.routesOnly) {
      const {routes,unresolved}=routeConnections(cards,connections);
      clearWire();
      if(unresolved.length){
        message('No clear route for '+unresolved.map(k=>k.split('/').slice(0,2).join(' → ')).join(', ')+'. Separate the steps and retry. Layout unchanged.');
        return;
      }
      command('route-only',routes);
      return;
    }
    const {positions,routes}=arrangeGraph(cards,connections,{...options,snap:snapGrid.checked},(viewport.offsetWidth-16)/zoom);
    for(const n of nodes.filter(n=>n.parentBlock)){
      const [,x,y]=positions.find(v=>v[0]===n.parentBlock.id);
      positions.push([n.id,coord(x+n.x-n.parentBlock.x),coord(y+n.y-n.parentBlock.y)]);
    }
    clearWire();
    command('arrange',positions,routes,sizes,options.group);
    viewport.scrollLeft=viewport.scrollTop=0;
  }catch(error){message(error.message);}
  finally{restore.forEach(reset=>reset());}
}
window.addEventListener('workflow-arrange', arrange);
function nextLocation() {
  for (let row = 0; row < 16; row++) {
    const y = viewport.scrollTop / zoom + 42 + row*180;
    for (let col = 0; col < 3; col++) {
      const x = viewport.scrollLeft / zoom + 30 + col*238;
      if (!nodes.some(node => !node.parentBlock && x+width+15>node.x && x<node.x+cardWidth(node)+15 && y+165>node.y && y<node.y+(cardHeights().get(node.id)||160)+15)) return {x,y};
    }
  }
  return {x:viewport.scrollLeft / zoom + 30,y:viewport.scrollTop / zoom + 42};
}

function compose(kind, point) {
  if (model?.run?.state !== 'Running' && (!model?.availableKinds || model.availableKinds.includes(kind)))
    command('add',kind,coord(point.x,12),coord(point.y));
}
const categoryOrder = ['input', 'prepare', 'segment', 'measure', 'script', 'analysis', 'export'];

function updatePalette(available, hasProjectInput, categories) {
  const key = JSON.stringify([available, hasProjectInput, categories, document.querySelector('#find').value]);
  if (key === paletteKey) return;
  paletteKey = key;
  palette.replaceChildren();
  const visible = Object.keys(kinds).filter(kind =>
    available.includes(kind) && !(kind === 'INPUT' && hasProjectInput));
  const order = kind => categoryOrder.indexOf(categories[kind]);
  visible.sort((a, b) => order(a) - order(b));
  const term = document.querySelector('#find').value.trim().toLowerCase();
  let previous;
  for (const kind of visible) {
    const [label, mark] = kinds[kind];
    if (!label.toLowerCase().includes(term)) continue;
    const add = button('', 'Add ' + label, () => compose(kind,nextLocation()), 'palette-card');
    add.dataset.category = categories[kind];
    if (previous !== categories[kind]) add.classList.add('category-start');
    previous = categories[kind];
    add.draggable = true;
    add.append(pictogram(mark,20),element('span','',label));
    add.addEventListener('dragstart', event => { event.dataTransfer.setData('text/plain',kind); event.dataTransfer.effectAllowed='copy'; });
    palette.append(add);
  }
}
viewport.addEventListener('dragover',event => { event.preventDefault(); event.dataTransfer.dropEffect='copy'; });
viewport.addEventListener('drop',event => { event.preventDefault(); const kind=event.dataTransfer.getData('text/plain'); if (kind in kinds) compose(kind,intrinsic(event)); });

function inputCleanup(node) {
  const detections = node.deleteDetections === true;
  const annotations = node.deleteAnnotations === true;
  if (detections && annotations) return 'Deletes detections and annotations on run';
  if (detections) return 'Deletes detections on run';
  if (annotations) return 'Deletes annotations on run';
  return '';
}

// Progress belongs to the last run, while bypass belongs to the current graph.
function progressFor(node) {
  const entry=runView()?.steps?.[node.id];
  return node.bypass || entry?.state==='Bypassed' ? null : entry;
}
function clockText(seconds){
  const n=Math.max(0,Math.floor(seconds));
  return n<60?n+'s':Math.floor(n/60)+'m '+n%60+'s';
}
function timeStatus(current){
  const since=Math.max(0,Math.floor((performance.now()-current.receivedAt)/1000));
  const elapsed=(current.elapsedSeconds||0)+since;
  const left=(current.etaSeconds??-1)-since;
  const percent=Math.max(0,Math.min(99,Math.floor(current.fraction*100)));
  return percent+'% · '+clockText(elapsed)+' elapsed'+(left>0?' · ~'+clockText(left)+' left':'');
}
// Keep time moving during a long script without requesting or rebuilding the graph every second.
setInterval(()=>{
  if(!model || !running())return;
  for(const card of board.querySelectorAll('.node[data-running]')){
    const current=runView()?.steps?.[card.dataset.node];
    if(current?.state==='Running')setRunningStatus(card,current);
  }
},1000);
function setRunningStatus(card,current){
  const label=card.querySelector('.state');
  const clock=timeStatus(current);
  const detail=current.message||'';
  const inPreview=card.querySelector('.preview-progress:not([hidden])');
  label.textContent=detail && !inPreview ? clock+' · '+detail : clock;
  label.title=[clock,detail].filter(Boolean).join('\n');
}
function labelStatus(node) {
  if(node.bypass)return 'Bypassed';
  if (node.missing) return 'Missing';
  const current = progressFor(node);
  if(current?.state==='Running')return timeStatus(current);
  if(current?.state==='Failed')return 'Step failed';
  if(testView() && current?.state==='Done' && node.kind==='INPUT')return 'Test copy';
  if(testView() && model.trial.excluded?.some(v=>v.endsWith(' · '+node.id)))return 'Excluded from test';
  if (current?.state === 'Deferred') return node.configured ? 'Ready for next run' : current.message;
  if (current?.state === 'Skipped') return current.message;
  if (current?.state === 'Done' && ['INPUT','HCS_PLATE','HCS_PLATE_QUALITY','CONFLUENCE','IMAGE_CHECK','EXPORT','OBJECT_CLASSIFIER','GROOVY','SAVE_RESULTS','OMERO_RESULTS'].includes(node.kind)) return current.message;
  if (current) return current.state;
  if (node.kind === 'INPUT') {
    const selection = model.imageCount ? model.imageCount + ' selected' : 'Choose images';
    return selection;
  }
  if (node.issues.length) return node.issues[0].level === 'error' ? 'Check inputs' : node.issues[0].level==='setup' ? 'Set parameters' : 'Review order';
  if (node.metadataStatus && node.configured) return node.metadataStatus;
  if (node.kind === 'HCS_PLATE' && node.hcsWells) return node.hcsWells + (node.hcsWells === 1 ? ' well selected' : ' wells selected');
  if (!node.configured && node.kind === 'INTERACTIVE_ANALYSIS') return 'Run to collect measurements';
  return node.configured ? 'Ready' : 'Set parameters';
}
function update(card,node) {
  if(node.fold){updateFold(card,node);return;}
  updatePreview(card,node);
  const current = progressFor(node);
  const label=card.querySelector('.state');
  const active=current?.state==='Running';
  card.toggleAttribute('data-running',active);
  if(active)setRunningStatus(card,current);
  else label.title=label.textContent=labelStatus(node);
  label.setAttribute('aria-label',[label.title,...node.issues.map(issue=>issue.message)].join('. '));
  card.querySelector('progress').value = Math.round((current?.fraction || 0)*100);
  card.classList.toggle('selected',model.selection === node.id);
  card.classList.toggle('is-bypassed',node.bypass);
  card.dataset.quality = current?.state === 'Failed' ? 'error' : node.issues.some(i => i.level === 'error') ? 'error' : node.issues.length ? 'warning' : '';
  card.title = [kinds[node.kind][0],current?.message, inputCleanup(node), ...node.issues.map(i=>i.message)].filter(Boolean).join('\n');
  if(node.bypass){
    for(const control of card.querySelectorAll('button,input'))control.disabled=!control.matches('.bypass')||running();
    return;
  }
  for (const control of card.querySelectorAll('button')) control.disabled = !control.matches('.guide,.eye,.browse-preview') && running();
  if (node.missing) {
    const settings = card.querySelector('.settings:not(.results)');
    if (settings) settings.disabled = true;
  }
  const keepOutput = card.querySelector('.output-retention input');
  if (keepOutput) keepOutput.disabled = node.missing || model.run?.state === 'Running';
  const results = card.querySelector('.results');
  if (results) {
    const available = testView() ? !model.trial.busy && model.trial.results?.includes(node.id)
        : model.run?.results?.includes(node.id) === true || model.previousAnalysis?.includes(node.id);
    results.disabled = node.missing || !available;
    const name = node.label || node.kind;
    results.title = !available ? 'Run '+name+' to see its results'
      : testView() ? 'Open test results for '+name
      : model.edited ? 'Open the last saved results for '+name+' · changes have not been run'
      : 'Open results for '+name;
    results.setAttribute('aria-label',results.title);
  }
}
const check=document.querySelector('#check');
const checks=document.querySelector('#checks');
const checklist=document.querySelector('#checks-list');
function showChecks(open){
  panelTo(open?'checks':'steps');
  check.setAttribute('aria-expanded',String(open));
  if(open) (checklist.querySelector('button') || document.querySelector('#checks-close')).focus();
  else check.focus();
}
check.addEventListener('click',()=>showChecks(checks.hidden));
document.querySelector('#checks-close').addEventListener('click',()=>showChecks(false));
document.addEventListener('keydown',e=>{if(e.key==='Escape' && !checks.hidden)showChecks(false);});
function locate(node) {
  if(panel==='checks')showChecks(false);
  const target=node.parentBlock||node;
  const card=[...board.querySelectorAll('.node')].find(item=>item.dataset.node===target.id);
  if(!card)return;
  autoFit=false;
  if(zoom<.72)setZoom(.85);
  viewport.scrollLeft=(target.x+card.offsetWidth/2)*zoom-viewport.clientWidth/2;
  viewport.scrollTop=(target.y+card.offsetHeight/2)*zoom-viewport.clientHeight/2;
  card.tabIndex=-1;
  card.focus({preventScroll:true});
  card.classList.add('located');
  setTimeout(()=>card.classList.remove('located'),2200);
  command('select',target.id);
  if(target.fold)message('Expand this group to edit '+node.label+'.');
  paint();
}
function updateStatus() {
  const ranks={error:0,setup:1,warning:2};
  const items=nodes.flatMap(node=>node.issues.map(issue=>({node,...issue})))
    .sort((a,b)=>ranks[a.level]-ranks[b.level]);
  const errors=items.filter(x=>x.level==='error').length;
  const setup=items.filter(x=>x.level==='setup').length;
  check.textContent = errors ? errors+' to fix' : setup ? setup+' to set up' : items.length ? items.length+' to review' : 'Connections valid';
  check.dataset.quality = errors ? 'error' : items.length ? 'warning' : '';
  checklist.replaceChildren();
  checklist.append(element('p','check-summary',nodes.length+' steps · '+model.displayLinks.length+' connections'));
  for(const item of items){
    const row=element('button','check-row');
    row.dataset.level=item.level;
    row.append(pictogram(kinds[item.node.kind][1],22));
    const text=element('span');
    text.append(element('strong','',item.node.label+' · '+item.node.id),element('span','',item.message));
    row.append(text);
    row.addEventListener('click',()=>locate(item.node));
    checklist.append(row);
  }
  if(!items.length)checklist.append(element('p','check-summary','Connections and required settings are present. Models, image data and server access are checked separately.'));
  const source=nodes.find(n=>n.kind==='INPUT');
  if(source && inputCleanup(source))checklist.append(element('p','check-note','Project images · '+inputCleanup(source)));
  if(nodes.some(n=>n.kind==='INTERACTIVE_ANALYSIS'&&!n.configured))
    checklist.append(element('p','check-note','Interactive Analysis will wait for you to choose plots after the run.'));
}
// The socket stays available for fan-out. Each existing connection has its own two grips.
// Keep links, port indicators and the inspector on the same measurement snapshot.
function stepStats(n) {
  if(testView())return model.trial.metrics?.[n.id];
  return model.run?.metrics?.[n.id] || model.historicalMetrics?.[n.id];
}
function outputInfo(n,kind,channels=[]){
  const stats=stepStats(n);
  const source=testView()?'Test copy':model.earlierRun?'Previous run':
    model.historical?'Saved run':model.historicalMetrics?'Last saved run':'Run output';
  const lines=dataLines(n.activeOutputs,stats,kind,channels);
  const notes=[];
  if(n.bypass)notes.push('Bypassed · matching inputs only');
  if(n.missing)notes.push('Extension unavailable');
  if(kind==='DATA' && n.outputKinds.includes('MEASUREMENTS') && !n.activeOutputs.includes('MEASUREMENTS'))
    notes.push('Measurement output inactive');
  if(kind==='DATA' && stats?.objectImages!=null && stats.objectImages!==stats.images)
    notes.push(quantity(stats.objectImages)+' fields with object coverage');
  if(channels.length)notes.push('Route · '+channels.map(c=>inspectLabels[c]).join(' + '));
  return {title:kind==='DATA'?'Available data':'Results',lines,notes,
    context:n.label+' · '+n.id, status:stats?source:'Before run · output types'};
}
function linkInfo(edge) {
  const n=nodes.find(n=>n.id===edge.source),target=nodes.find(n=>n.id===edge.target);
  const info=outputInfo(n,edge.kind,edge.channels);
  info.context=n.id+' → '+target.id;
  if(edge.kind==='DATA' && target.requiredMeasurement){
    info.notes.push('Filter needs '+target.requiredMeasurement);
    const missing=stepStats(target)?.missingMeasurementValues;
    if(missing)info.notes.push(quantity(missing)+' skipped · value missing or non-finite');
  }
  if(edge.blocked)info.notes.push('No clear path · separate the steps to reveal this connection');
  if(edge.invalid)info.notes.push('Unavailable route · check step settings');
  return info;
}
function portInfo(n,side,kind) {
  if (side==='output')return outputInfo(n,kind);
  const incoming=model.displayLinks.filter(l=>l.target===n.id && l.kind===kind);
  if(incoming.length===1)return linkInfo(incoming[0]);
  const types=n.inputKinds.filter(t=>visualType(t)===kind);
  const notes=[];
  if(n.requiredMeasurement && kind==='DATA')notes.push('Filter needs '+n.requiredMeasurement);
  if(incoming.length>1){
    const sources=incoming.map(l=>nodes.find(s=>s.id===l.source));
    const actual=[...new Set(incoming.flatMap(l=>linkInfo(l).lines.map(row=>row[0])))];
    notes.push('Inspect each source for counts. Shared images are processed once.');
    return {title:'Connected inputs',context:n.label+' · '+n.id,lines:actual.map(t=>[t,ports[t][0]]),
      notes,status:sources.map(s=>s.id).join(', ')};
  }
  return {title:kind==='DATA'?'Data input':'Results input',context:n.label+' · '+n.id,
    lines:types.map(t=>[t,ports[t][0]]),notes,status:types.length>1?'Accepts any compatible route':'Required type'};
}
function indicators(types) {
  const marks=element('span','data-marks');
  marks.setAttribute('aria-hidden','true');
  for(const type of types){
    const dot=element('i');dot.dataset.type=type;
    marks.append(dot);
  }
  return marks;
}
function infoText(info){
  return [info.title,info.context,info.status,...info.lines.map(row=>row[1]),...info.notes].join(' · ');
}
function infoRows(info) {
  const box=element('div','data-description');
  for(const [type,value] of info.lines){
    const row=element('div','data-line',value);
    row.dataset.type=type;
    box.append(row);
  }
  for(const text of info.notes)box.append(element('div','data-detail',text));
  return box;
}

const bubble=element('div','data-tooltip');
bubble.setAttribute('role','tooltip');
bubble.id='connection-tooltip';
bubble.hidden=true;
document.body.append(bubble);
let tipOwner=null;
function hideDataTip(){
  tipOwner=null;
  bubble.hidden=true;
}
function showDataTip(owner,x,y) {
  if(wire||drag||shaping||pan||marquee||!owner?.describe)return hideDataTip();
  if(tipOwner!==owner){
    const info=owner.describe();
    bubble.replaceChildren(element('strong','',info.title),element('div','data-context',info.context),
      element('div','data-status',info.status),infoRows(info));
    bubble.hidden=false;
    tipOwner=owner;
  }
  const w=bubble.offsetWidth,h=bubble.offsetHeight;
  bubble.style.left=Math.max(6, x+w+20>window.innerWidth ? x-w-14 : x+14)+'px';
  bubble.style.top=Math.max(6,Math.min(window.innerHeight-h-6,y+14))+'px';
}
function describeElement(el,describe) {
  el.describe=describe;
  el.addEventListener('pointerenter',e=>showDataTip(el,e.clientX,e.clientY));
  el.addEventListener('pointerleave',hideDataTip);
  el.addEventListener('focusin',()=>{
    const r=el.getBoundingClientRect();
    showDataTip(el,r.left+r.width/2,r.top+r.height/2);
  });
  el.addEventListener('focusout',hideDataTip);
}
viewport.addEventListener('pointerdown',hideDataTip,true);
viewport.addEventListener('scroll',hideDataTip);
window.addEventListener('blur',hideDataTip);
document.addEventListener('keydown',e=>{if(e.key==='Escape')hideDataTip();});
function updateDataMarks(){
  for(const el of board.querySelectorAll('.port')){
    const hit=el.querySelector('.socket'),n=nodes.find(n=>n.id===hit.dataset.step);
    const info=portInfo(n,hit.dataset.side,hit.dataset.port);
    const types=hit.dataset.port==='RESULTS'?[]:[...new Set(info.lines.map(r=>r[0]))];
    if(el.dataset.types!==types.join(' ')){
      el.dataset.types=types.join(' ');
      el.querySelector('.data-marks').replaceWith(indicators(types));
    }
    hit.setAttribute('aria-label',infoText(info));
  }
  for(const edge of edges){
    const info=linkInfo(edge);
    const types=[...new Set(info.lines.map(r=>r[0]))];
    if(edge.badge.dataset.types!==types.join(' ')){
      edge.badge.dataset.types=types.join(' ');
      edge.badge.replaceChildren(indicators(types));
    }
    edge.badge.setAttribute('aria-label',infoText(info));
  }
  if(tipOwner) {
    const owner=tipOwner;tipOwner=null;
    if(owner.isConnected){
      const info=owner.describe();
      bubble.replaceChildren(element('strong','',info.title),element('div','data-context',info.context),
        element('div','data-status',info.status),infoRows(info));
      tipOwner=owner;
    }else hideDataTip();
  }
}

// Short wires keep the indicators on the sockets. Add a second set along longer wires,
// clear of the editing grips. Hit testing uses board coordinates at any zoom.
function placeBadge(edge,heights) {
  const badge=edge.badge;
  badge.hidden=true;
  if(edge.kind==='RESULTS'||edge.invalid||zoom<.55||wire||shaping)return;
  const path=edge.trace;
  let length=0;
  for(let i=1;i<path.length;i++)length+=Math.hypot(path[i].x-path[i-1].x,path[i].y-path[i-1].y);
  if(length<60)return;
  let remaining=length*.5;
  for(let i=1;i<path.length;i++){
    const a=path[i-1],b=path[i],dx=b.x-a.x,dy=b.y-a.y,len=Math.hypot(dx,dy);
    if(len<remaining||!len){remaining-=len;continue;}
    const x=a.x+dx*remaining/len,y=a.y+dy*remaining/len;
    const pos=Math.abs(dx)>=Math.abs(dy)?{x,y:y-15}:{x:x-21,y};
    if(pos.x<16||pos.y<10||nodes.some(n=>!n.parentBlock&&pos.x+16>n.x&&pos.x-16<n.x+cardWidth(n)
         &&pos.y+9>n.y&&pos.y-9<n.y+heights.get(n.id)))return;
    if(edge.points.some(p=>Math.abs(p.x-pos.x)<21&&Math.abs(p.y-pos.y)<12))return;
    place(badge,pos);
    badge.hidden=false;
    break;
  }
}
function nearConnection(p) {
  let nearest=null,best=(6/zoom)**2;
  for(const edge of edges){
    const path=edge.trace||[];
    for(let i=1;i<path.length;i++){
      const a=path[i-1],b=path[i],dx=b.x-a.x,dy=b.y-a.y;
      const t=Math.max(0,Math.min(1,((p.x-a.x)*dx+(p.y-a.y)*dy)/(dx*dx+dy*dy||1)));
      const dist=(a.x+t*dx-p.x)**2+(a.y+t*dy-p.y)**2;
      if(dist<best){best=dist;nearest=edge;}
    }
  }
  return nearest;
}
board.addEventListener('pointermove',event=>{
  if(wire||drag||pan||marquee||shaping)return;
  if(event.target.closest('.port,.wire-badge'))return;
  const edge=event.target===board?nearConnection(intrinsic(event)):event.target.edge;
  if(edge)showDataTip(edge.badge,event.clientX,event.clientY);
  else if(tipOwner)hideDataTip();
});
board.addEventListener('pointerleave',hideDataTip);

function endpointGrip(edge,side){
  const output=side==='output', key=output?'source':'target', other=output?'target':'source';
  const peers=edges.filter(e=>e[key]===edge[key] && e.sourceOutput===edge.sourceOutput)
    .sort((a,b)=>nodes.find(n=>n.id===a[other]).y-nodes.find(n=>n.id===b[other]).y);
  const handle=mini('','Drag to change '+(output?'source':'destination')+' · '+edge.source+' → '+edge.target,()=>{},'end-grip '+side);
  handle.offset=(peers.indexOf(edge)-(peers.length-1)/2)*13;
  handle.style.setProperty('--pin',edge.color);
  handle.edge=edge;
  handle.normalTitle=handle.title;
  handle.dataset.source=edge.source;
  handle.dataset.target=edge.target;
  handle.addEventListener('pointerdown',e=>{
    if(e.button!==0||running())return;
    e.preventDefault();e.stopPropagation();
    handle.setPointerCapture(e.pointerId);
    wire={edge,side,port:edge.sourceOutput,point:intrinsic(e),startX:e.clientX,startY:e.clientY};
    board.dataset.wiring=wire.port;
    board.dataset.reconnect=side;
    highlightCompatible(side,output?edge.to:edge.from,wire.port);
    message('Move the '+(output?'source':'destination')+' to another '+ports[wire.port][0]+' '+side+' · Drop on empty canvas to disconnect · Esc cancels');
    paint();
  });
  board.append(handle);
  return handle;
}
function highlightCompatible(side,other,kind) {
  for(const socket of board.querySelectorAll('.socket')){
    if(socket.dataset.side!==side)continue;
    const owner=nodes.find(n=>n.id===socket.dataset.step);
    const valid=socket.dataset.port===kind && (side==='input'?accepts(other,owner,kind):accepts(owner,other,kind));
    socket.classList.toggle('compatible',valid);
  }
}
function beginWire(node,port,point) {
  wire={from:node,port,point};
  board.dataset.wiring = port;
  highlightCompatible('input',node,port);
  message('Connect ' + ports[port][0].toLowerCase() + ' to an input of the same type.');
  drawEdges();
}
function clearWire() {
  board.querySelectorAll('.compatible').forEach(el=>el.classList.remove('compatible'));
  delete board.dataset.reconnect;
  wire=null;
  delete board.dataset.wiring;
  message('');
  drawEdges();
}
function finishWire(node,port) {
  if (wire?.from && wire.from !== node && wire.port === port) {
    if(!accepts(wire.from,node,port)){
      clearWire();message('This step needs a different data type. Check the input tooltip.');return;
    }
    command('wire',wire.from.id,node.id,port);
  }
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
  if(side==='output' && !visiblePorts(node.activeOutputs).includes(type)){
    port.classList.add('inactive');
    hit.title=node.bypass?'Bypassed · no matching input':'Enable this output in Settings';
  }
  if (side==='output' && !node.bypass) hit.addEventListener('pointerdown',event => {
    if (!hit.disabled && event.button===0) { event.preventDefault(); beginWire(node,type,intrinsic(event)); }
  });
  const label=element('span','port-name',name);
  port.title='';
  hit.removeAttribute('title');
  const contents=[label,indicators([])];
  port.append(...(side==='input' ? [hit,...contents] : [...contents.reverse(),hit]));
  describeElement(port,()=>portInfo(node,side,type));
  return port;
}
function paint() {
  if (paintFrame) return;
  paintFrame=requestAnimationFrame(()=>{paintFrame=0;drawEdges();});
}
function startMove(event,node,card) {
  if(node.bypass || event.button!==0 || running() || model.historical || wire || shaping || marquee)return;
  const ctrl=event.ctrlKey||event.metaKey;
  if(ctrl && !picked.has(node.id))return; // Ctrl-click adds this card on click.
  event.preventDefault();
  const head=event.currentTarget;
  head.setPointerCapture(event.pointerId);
  const selected=picked.has(node.id)?picked:new Set([node.id]);
  const elements=new Map([...board.querySelectorAll('.node')].map(e=>[e.dataset.node,e]));
  const members=nodes.filter(n=>selected.has((n.parentBlock||n).id))
    .map(n=>({node:n,x:n.x,y:n.y,el:elements.get(n.id)}));
  const ids=new Set(members.map(m=>m.node.id));
  const internal=edges.filter(e=>ids.has(e.source)&&ids.has(e.target))
    .map(edge=>({edge,points:edge.savedPoints}));
  drag={node,card,members,anchor:members.find(m=>m.node===node),ids,internal,cx:event.clientX,cy:event.clientY,moved:false};
  head.addEventListener('lostpointercapture',cancelMove,{once:true});
}
function applyMove(d,delta){
  d.delta=delta;
  for(const m of d.members){
    m.node.x=m.x+delta.x;
    m.node.y=m.y+delta.y;
    if(m.el)m.el.style.transform='translate('+m.node.x+'px,'+m.node.y+'px)';
  }
  for(const {edge,points} of d.internal)edge.savedPoints=shiftPoints(points,delta);
  paint();
}
function cancelMove(){
  if(!drag)return;
  if(drag.moved)applyMove(drag,{x:0,y:0});
  drag=null;
}
function finishMove(){
  const d=drag;
  drag=null;
  if(!d.moved)return;
  d.card.dataset.moved='true';
  setTimeout(()=>delete d.card.dataset.moved,150);
  if(d.members.length===1)command('move',d.node.id,d.node.x,d.node.y);
  else command('move-group',[...d.ids],d.delta.x,d.delta.y);
}
viewport.addEventListener('pointermove',event => {
  if(marquee){moveMarquee(event);return;}
  if (pan) {
    viewport.scrollLeft = pan.left + pan.x - event.clientX;
    viewport.scrollTop = pan.top + pan.y - event.clientY;
    return;
  }
  if (wire?.point) { wire.point=intrinsic(event); paint(); }
  if (!drag) return;
  const dx=event.clientX-drag.cx,dy=event.clientY-drag.cy;
  if(!drag.moved && Math.hypot(dx,dy)<4)return;
  if(!drag.moved && !picked.has(drag.node.id))selectSteps([]);
  drag.moved=true;
  applyMove(drag,translation(drag.members,dx/zoom,dy/zoom,snapGrid.checked,drag.anchor));
});
viewport.addEventListener('pointerup',event => {
  if(marquee)moveMarquee(event);
  finishCanvas();
  if(drag)finishMove();
  if (wire?.point) {
    if(wire.edge){
      const dest=document.elementFromPoint(event.clientX,event.clientY);
      const hit=dest?.closest('.socket:enabled')?.dataset;
      const {edge,port,side,startX,startY}=wire;
      clearWire();
      // A click, Escape, an incompatible port or a drop on a card preserves the old connection.
      if([board,surface].includes(dest) && Math.hypot(event.clientX-startX,event.clientY-startY)>=7){
        command('unwire',edge.source,edge.target,port);
        return;
      }
      if(!hit || hit.side!==side || hit.port!==port)return;
      const a=side==='output'?hit.step:edge.source, b=side==='input'?hit.step:edge.target;
      if(a!==b && (a!==edge.source || b!==edge.target))command('rewire',a,b,port,edge.source,edge.target);
      return;
    }
    const hit = event.target.closest('.socket');
    if (hit && !hit.disabled && hit.dataset.side==='input') finishWire(nodes.find(n=>n.id===hit.dataset.step),hit.dataset.port);
    else { wire.point=null; drawEdges(); }
  }
});
function cancelGestures(){
  finishCanvas(true);
  cancelMove();
  panMode(false);
}
viewport.addEventListener('pointercancel',()=>{cancelGestures();if(wire)clearWire();});
window.addEventListener('blur',cancelGestures);
document.addEventListener('keydown',event=>{if(event.key==='Escape' && wire) clearWire();});

function draw() {
  hideDataTip();
  board.replaceChildren(wireLayer());
  for (const node of nodes) {
    if(node.parentBlock)continue;
    const [label,mark] = kinds[node.kind];
    const card = element('article','node');
    card.dataset.node=node.id;
    card.style.width=cardWidth(node)+'px';
    card.classList.toggle('fold',!!node.fold);
    if(node.fold)card.addEventListener('dblclick',e=>{if(!e.target.closest('button'))command('group','toggle',node.id);});
    if(node.group&&!node.fold)card.classList.add('member');
    card.dataset.category=model.categories[node.kind];
    card.setAttribute('aria-label',label);
    card.style.transform='translate('+node.x+'px,'+node.y+'px)';
    card.addEventListener('click',e=>{
      if(card.dataset.moved||node.bypass)return;
      if(e.target.closest('button,input,select,label,.port,.resize'))return;
      if(e.ctrlKey||e.metaKey){togglePick(node);return;}
      viewport.focus({preventScroll:true});
      selectSteps([node.id]);
      command('select',node.id);
      if(panel==='steps' && !node.fold)panelTo('inspector');
    });
    const head=element('div','head');
    head.append(pictogram(node.fold?'workflow':mark,25),element('strong','',node.fold?node.group.title:label));
    if(!node.fold){
      const actions=element('span','node-actions');
      actions.append(button('guide','Help · '+label,()=>command('guide',node.id),'icon-btn guide'));
      if(node.canBypass){
        const toggle=button('bypass',node.bypass?'Enable step':'Bypass step',()=>command('bypass',node.id),'icon-btn bypass');
        toggle.setAttribute('aria-pressed',String(node.bypass));
        actions.append(toggle);
      }
      if (node.canRemove) actions.append(button('trash','Remove step',()=>command('remove',node.id),'icon-btn remove'));
      head.append(actions);
    }
    head.addEventListener('pointerdown',event=>startMove(event,node,card));
    card.append(head);
    if(node.fold){
      const count=Math.max(foldedPorts(card,node,'input'),foldedPorts(card,node,'output'));
      const label=element('div','state');
      label.style.marginTop=(count*26+6)+'px';
      card.append(label);
      addControls(card,node);
      const meter=element('progress');meter.max=100;card.append(meter);
      board.append(card);updateFold(card,node);continue;
    }
    Object.keys(node.inputs).forEach((type,index)=>card.append(makePort(node,type,'input',index)));
    Object.keys(node.outputs).forEach((type,index)=>card.append(makePort(node,type,'output',index)));
    const foot=element('div','node-footer');
    foot.style.marginTop = (Math.max(Object.keys(node.inputs).length,Object.keys(node.outputs).length)*26+5)+'px';
    const state=element('span','state');
    state.setAttribute('role','status');
    state.addEventListener('click',()=>{ if(node.issues.length)message(node.issues.map(issue=>issue.message).join(' ')); });
    const labelSettings=node.kind==='INPUT'?'Choose images':'Settings';
    const settings=button(labelSettings,labelSettings+' · '+label,()=>command('configure',node.id),'settings');
    if (['COMPARE_SEGMENTATIONS','PLATE_ANALYSIS','TRACK_ANALYSIS'].includes(node.kind) || node.kind === 'TRACKASTRA' || node.kind === 'ANALYSIS' || node.kind === 'INTERACTIVE_ANALYSIS' || node.kind === 'HCS_PLATE_QUALITY' || node.kind === 'CONFLUENCE') {
      const actions = element('div','result-actions');
      actions.append(settings, button('Results','Open results · '+label,
              ()=>command(testView()?'test-result':'results',node.id),'settings results'));
      foot.classList.add('analysis-footer');
      foot.append(state, actions);
    } else foot.append(state,settings);
    const meter=element('progress');
    meter.max=100;
    meter.setAttribute('aria-label',label+' progress');
    card.append(foot);
    // Keep destructive source settings legible even when the status is truncated.
    if(node.kind==='INPUT' && inputCleanup(node))card.append(element('div','cleanup-warning',inputCleanup(node)));
    if (typeof node.keepOutputInProject === 'boolean') {
      const option = element('label','output-retention');
      const plate=node.kind==='HCS_PLATE';
      option.title = plate?'Clear to use a separate QuPath field project for this workflow. Existing entries stay where they are.':'Clear to remove these project entries after a successful run. The image files stay in the run folder.';
      const keep = element('input');
      keep.type = 'checkbox';
      keep.checked = node.keepOutputInProject;
      keep.addEventListener('change', () => command('keep-output', node.id, keep.checked));
      option.addEventListener('click', event => event.stopPropagation());
      option.append(keep,element('span','',plate?'Keep fields in project':'Keep images in project'));
      card.append(option);
    }
    addControls(card,node);
    card.append(meter);
    update(card,node);
    board.append(card);
  }
  for (const edge of edges) {
    edge.color=edge.invalid?'#ea9691':ports[edge.channels.length===1 ? edge.channels[0] : edge.kind][1];
    const badge=element('span','wire-badge');
    badge.dataset.source=edge.source;
    badge.dataset.target=edge.target;
    badge.dataset.kind=edge.kind;
    badge.setAttribute('role','img');
    badge.tabIndex=0;
    describeElement(badge,()=>linkInfo(edge));
    edge.badge=badge;
    board.append(badge);
    const drop=button('unlink','Remove '+ports[edge.sourceOutput][0].toLowerCase()+' connection',
      ()=>command('unwire',edge.source,edge.target,edge.sourceOutput),'unlink');
    drop.id='edge-'+edge.id;
    drop.disabled=model.run?.state==='Running';
    board.append(drop);
    edge.ends=['output','input'].map(side=>endpointGrip(edge,side));
    for(const handle of edge.ends)handle.disabled=running();
  }
  updateDataMarks();
  markPicked();
  updateStatus();
  drawEdges();
}

// For a card resize, retain the mounted preview images, navigation state and decoded icons.
// Topology, groups, preview toggles and changes to other settings still take the full render path.
function resizeInPlace(next){
  if(!model || model.session!==next.session || model.editorVersion!==next.editorVersion
      || shaping || drag || wire || next.workflow.editor?.groups?.length)return false;
  const before=model.workflow,after=next.workflow;
  if(!before.editor || !after.editor || before.editor.groups?.length)return false;
  const stripped=g=>JSON.stringify({...g,editor:{...g.editor,boxes:null},steps:g.steps.map(s=>({...s,x:0,y:0}))});
  if(stripped(before)!==stripped(after))return false;
  const cards=[...board.querySelectorAll('.node')];
  const byId=new Map(after.steps.map(n=>[n.id,n]));
  const changes=[];
  for(const card of cards){
    const id=card.dataset.node, n=nodes.find(v=>v.id===id), step=byId.get(id);
    const box=after.editor.boxes?.[id] || {preview:false,width,extra:0};
    if(!n || !step || boxFor(n).preview!==box.preview)return false;
    if(boxFor(n).width!==box.width || boxFor(n).extra!==box.extra || n.x!==step.x || n.y!==step.y)
      changes.push({card,n,step,box});
  }
  if(!changes.length || cards.length!==after.steps.length)return false;
  for(const {card,n,step,box} of changes){
    n.x=step.x;n.y=step.y;
    card.style.transform='translate('+n.x+'px,'+n.y+'px)';
    card.style.width=box.width+'px';
    if(box.preview)card.querySelector('.preview-frame').style.height=previewHeight(box);
    else card.querySelector('.extension-space').style.height=box.extra+'px';
  }
  return true;
}
async function render(raw) {
  const next=JSON.parse(raw);
  if(!next.workflow)return;
  for(const run of [next.run,next.trial])for(const step of Object.values(run?.steps||{}))step.receivedAt=performance.now();
  next.displayLinks=visibleLinks(next.workflow.links,next.workflow.editor?.routes);
  if (!model || next.session!==model.session || next.editorVersion!==model.editorVersion) {
    picked.clear();
    if(!model || next.session!==model.session){copiedBox=null;copyRequest=null;}
    // Loading an existing graph must not rewrite coordinates or add an undo entry.
    snapGrid.checked=true;
    board.classList.add('snap-grid-on');
  }
  snapGrid.disabled=next.historical || next.run?.state==='Running' || !!next.trial?.busy;
  document.documentElement.classList.toggle('light',!next.dark);
  updateGrid();
  updatePalette(next.availableKinds ?? Object.keys(kinds), next.workflow.steps.some(step => step.kind === 'INPUT'), next.categories);
  const key=JSON.stringify([next.session,next.workflow]);
  if(model?.run?.token!==next.run?.token || model?.trial?.token!==next.trial?.token){
    hideDataTip();
    for(const n of board.querySelectorAll('.preview img'))n.removeAttribute('src');
    for(const table of board.querySelectorAll('.preview .metrics')){
      delete table.dataset.key;table.replaceChildren();table.hidden=true;
    }
  }
  if(model?.key===key || resizeInPlace(next)) {
    model={...next,key};
    for(const card of board.querySelectorAll('.node'))update(card,nodes.find(n=>n.id===card.dataset.node));
    updateDataMarks();
    markPicked();
    for(const drop of board.querySelectorAll('.unlink,.route,.end-grip'))drop.disabled=running();
    refreshPanels();
    drawEdges();
    return;
  }
  const version=++revision;
  const rete=new NodeEditor();
  for(const step of next.workflow.steps) {
    const node=new ClassicPreset.Node(kinds[step.kind][0]);
    const {inputs,outputs,...fields}=step;
    Object.assign(node,fields);
    node.inputKinds=inputs;
    node.outputKinds=outputs;
    for(const type of visiblePorts(inputs)) node.addInput(type,new ClassicPreset.Input(sockets[type],ports[type][0],true));
    for(const type of visiblePorts(outputs)) node.addOutput(type,new ClassicPreset.Output(sockets[type],ports[type][0],true));
    await rete.addNode(node);
  }
  const invalidLinks=[];
  for(const link of next.displayLinks) {
    const type=link.kind;
    const source=rete.getNode(link.source),target=rete.getNode(link.target);
    if(source.outputs[type] && target.inputs[type]){
      const connection=new ClassicPreset.Connection(source,type,target,type);
      connection.channels=link.channels;
      connection.kind=type;
      connection.points=link.points;
      connection.invalid=link.channels.some(c=>!source.activeOutputs.includes(c)||!target.inputKinds.includes(c))
        || (target.kind==='OMERO_RESULTS' && source.kind!=='ANALYSIS');
      await rete.addConnection(connection);
    }else invalidLinks.push({...link,id:'legacy-'+invalidLinks.length,sourceOutput:type,targetInput:type,invalid:true});
  }
  if(version!==revision)return;
  cancelGestures();
  wire=null;
  delete board.dataset.wiring;
  delete board.dataset.reconnect;
  message('');
  const firstPaint=!model || model.session!==next.session;
  const pasted=!firstPaint && next.pasteVersion!==model.pasteVersion;
  closeStepMenu();
  if(pasted){
    picked.clear();
    for(const id of next.pastedSteps)picked.add(id);
  }
  if(shaping)cancelShape();
  if(firstPaint){panelTo('steps');checks.hidden=true;check.setAttribute('aria-expanded','false');picked.clear();paletteKey=null;wire=null;drag=null;shaping=null;}
  model={...next,key};
  nodes=rete.getNodes();
  edges=[...rete.getConnections(), ...invalidLinks];
  foldNodes();
  draw();
  if(pasted){
    const first=board.querySelector('.node.picked');
    first?.scrollIntoView({block:'nearest',inline:'nearest'});
  }
  refreshPanels();
  if(firstPaint && window.innerWidth<1030) scheduleFit();
  send('rendered',next.session+':'+nodes.length).catch(()=>{});
}
window.addEventListener('resize', paint);
new ResizeObserver(()=>{paint();scheduleFit();}).observe(viewport);
let pollFailures=0;
async function poll() {
  try{
    const requested=stateRevision;
    const response=await fetch(requested===null?'state':'state?since='+requested,{cache:'no-store'});
    if (response.status===204){pollFailures=0;return;}
    if(!response.ok)throw new Error('QuPath connection unavailable');
    const raw=await response.text();
    await render(raw);
    pollFailures=0;
    if(requested===stateRevision)stateRevision=response.headers.get('X-CI-Revision');
  }catch(error){
    message(String(error.message));
    if(++pollFailures===3)reportFault();
  }
  finally{setTimeout(poll,200);}
}
const findStep = document.querySelector('#find');
function filterSteps() {
  if(model) updatePalette(model.availableKinds ?? Object.keys(kinds), model.workflow.steps.some(s=>s.kind==='INPUT'), model.categories);
}
findStep.addEventListener('input',filterSteps);
findStep.addEventListener('keydown',e=>{
  if(e.key==='Escape'){findStep.value='';filterSteps();findStep.blur();}
  if(e.key==='Enter' && palette.childElementCount===1)palette.firstElementChild.click();
});
document.addEventListener('keydown',e=>{
  if(e.key==='/' && e.target.tagName!=='INPUT'){e.preventDefault();findStep.focus();findStep.select();}
});

// Subworkflows keep the original Rete graph and expose real pins on the compact card.
const picked=new Set();
let shaping=null;
function testView(){return model?.trial && (panel==='trial'||model.trial.busy);}
function runView(){return testView()?model.trial:model.run;}
function running(){return model?.run?.state==='Running'||!!model?.trial?.busy;}
function boxFor(n){return model?.workflow.editor?.boxes?.[n.id] || {width,extra:0,preview:false};}
function cardWidth(n){return n.fold?300:boxFor(n).width;}
function routeKey(e){return [e.source,e.target,e.sourceOutput].join('/');}
function mini(text,title,fn,cls=''){
  const b=button('',title,fn,'mini '+cls);
  b.textContent=text;
  return b;
}
const groupHint='Group selected steps · Ctrl+G';
const grouping=mini('Group',groupHint,()=>{
  command('group','create',[...picked]);
},'group-selection');
const insert=mini('Insert','Insert a subworkflow from this project',()=>{
  const p=nextLocation();command('group','insert',coord(p.x,12),coord(p.y),snapGrid.checked);
});
document.querySelector('#group-context').append(grouping);
document.querySelector('.group-tools').append(insert);
insert.prepend(pictogram('workflow',15));
function selectSteps(ids){
  picked.clear();
  for(const id of ids)picked.add(id);
  markPicked();
}
function markPicked(){
  const eligible=nodes.every(n=>!picked.has(n.id) || !n.group && !['INPUT','HCS_PLATE'].includes(n.kind));
  board.classList.toggle('has-selection',picked.size>0);
  grouping.title=picked.size>40?'Choose at most 40 steps.':eligible?groupHint:'Only ungrouped processing steps can be grouped. Ctrl-click sources or groups to deselect them.';
  grouping.textContent=picked.size?'Group ('+picked.size+')':'Group';
  grouping.hidden=picked.size<2;
  grouping.parentElement.hidden=grouping.hidden;
  caption.parentElement.classList.toggle('grouping',!grouping.hidden);
  grouping.disabled=!eligible || picked.size<2 || picked.size>40 || running() || model.historical;
  insert.disabled=running();
  for(const el of board.querySelectorAll('.node')){
    el.classList.toggle('picked',picked.has(el.dataset.node));
    el.setAttribute('aria-selected',String(picked.has(el.dataset.node)));
  }
}
function togglePick(n){
  if(n.bypass||running()||model.historical)return;
  viewport.focus({preventScroll:true});
  if(picked.has(n.id))picked.delete(n.id);else picked.add(n.id);
  markPicked();
}
function foldNodes(){
  const groups=model.workflow.editor?.groups||[];
  const byId=new Map(nodes.map(n=>[n.id,n]));
  for(const group of groups){
    const members=group.members.map(id=>byId.get(id)).filter(Boolean);
    const anchor=members[0];
    for(const n of members)n.group=group;
    if(!group.collapsed)continue;
    anchor.fold=members;
    for(const n of members.slice(1))n.parentBlock=anchor;
  }
  for(const e of edges){
    e.from=byId.get(e.source);e.to=byId.get(e.target);
    e.savedPoints=e.points;
    e.points=e.savedPoints.map(p=>({...p}));
  }
  edges=edges.filter(e=>(e.from.parentBlock||e.from)!==(e.to.parentBlock||e.to));
  for (const id of picked)if(!byId.has(id)||byId.get(id).bypass||byId.get(id).parentBlock)picked.delete(id);
}
function foldedPorts(card,n,side){
  let index=0;
  for(const child of n.fold){
    for(const type of Object.keys(side==='input'?child.inputs:child.outputs)){
      const participates=edges.some(e=>side==='input'?e.target===child.id&&e.targetInput===type:e.source===child.id&&e.sourceOutput===type);
      const internal=model.workflow.links.some(l=>n.group.members.includes(l.source)&&n.group.members.includes(l.target)
        && (side==='input'?l.target:l.source)===child.id && visualType(l.port)===type);
      if(internal&&!participates)continue;
      const p=makePort(child,type,side,index++);
      if(child.bypass)p.classList.add('locked');
      const label=p.querySelector('.port-name');
      label.textContent=child.label.replace(/^CI /,'')+' · '+ports[type][0];
      label.setAttribute('aria-label',child.id+' · '+ports[type][0]);card.append(p);
    }
  }
  return index;
}
function updateFold(card,n){
  const progress=n.fold.map(c=>c.bypass?{fraction:1}:progressFor(c));
  const active=progress.findIndex(v=>v?.state==='Running'||v?.state==='Failed');
  const done=progress.filter(v=>v?.fraction===1).length;
  card.querySelector('.state').textContent=active>=0?n.fold[active].label+' · '+progress[active].state:
    done?done+' / '+progress.length+' complete':n.fold.length+' steps';
  card.querySelector('.state').title=card.querySelector('.state').textContent;
  card.querySelector('progress').value=100*progress.reduce((s,v)=>s+(v?.fraction||0),0)/progress.length;
  card.title=n.group.title+'\n'+n.fold.map(c=>c.label+' · '+labelStatus(c)).join('\n');
  card.dataset.quality=progress.some(v=>v?.state==='Failed')||n.fold.some(c=>c.issues.some(i=>i.level==='error'))?'error':n.fold.some(c=>c.issues.length)?'warning':'';
  for(const btn of card.querySelectorAll('button'))btn.disabled=running()||!!btn.closest('.locked');
}
function updateMetrics(container,view){
  container.hidden=!view?.rows?.length;
  if(container.hidden || container.dataset.key===view.tableKey)return;
  container.dataset.key=view.tableKey;
  const table=element('table');
  const head=table.createTHead().insertRow();
  for(const name of ['Measurement','n','Mean'])head.append(element('th','',name));
  const body=table.createTBody();
  for(const row of view.rows){
    const tr=body.insertRow();
    const mean=row.flag?(row.mean*100).toFixed(2)+'%':Number(row.mean.toPrecision(4)).toString();
    for(const text of [row.name,String(row.n),mean]){
      const cell=tr.insertCell();
      cell.title=cell.textContent=text;
    }
  }
  container.replaceChildren(table);
  container.scrollTop=0;
}

// Measure only settled layout, including the space taken by navigation and the CSS zoom.
// Keep image dimensions out of the workflow and undo history.
let plotTimer;
function schedulePlotSizes(){
  clearTimeout(plotTimer);
  plotTimer=setTimeout(()=>{
    if(!model || testView())return;
    for(const card of board.querySelectorAll('.node')){
      const id=card.dataset.node, view=model.previews?.[id];
      if(!view?.plotWidth)continue;
      const rect=card.querySelector('.preview')?.getBoundingClientRect();
      if(!rect?.width || !rect.height)continue;
      const pixels=value=>Math.min(2560,Math.ceil(value*(model.outputScale || window.devicePixelRatio || 1)));
      const w=pixels(rect.width),h=pixels(rect.height);
      if(w!==view.plotWidth || h!==view.plotHeight)command('plot-size',model.session,id,w,h);
    }
  },120);
}
// One clock for each connected detector/tracker pair on the same movie.
// Fetch both overlays concurrently and swap them together, even during scrubbing.
let spotPolling=false,spotRevision=-1;
const spotGroups=new Map();
function spotBars(id){
  return [...board.querySelectorAll('.spot-timebar:not([hidden])')].filter(b=>b.clock===id);
}
// Keep seeks, transport changes and acknowledgements in gesture order.
let spotTransport=Promise.resolve();
function spotCommand(id,action,value=0){
  spotTransport=spotTransport.then(()=>command('spot-time',id,action,value));
  return spotTransport;
}
async function presentSpots(group){
  if(group.loading)return;
  const state=group.state,bars=spotBars(state.id);
  if(!bars.length)return;
  const sources=bars.map(b=>b.source);
  const current=()=>group.state===state&&bars.every((b,i)=>b.isConnected&&b.source===sources[i]);
  group.loading=true;
  try{
    const frames=await Promise.all(bars.map(b=>b.prepare(state.frame)));
    if(!current())return;
    bars.forEach((b,i)=>b.present(state.frame,frames[i]));
    if(state.playing)spotCommand(state.id,'painted',state.revision);
  }catch(e){
    if(current()){
      spotCommand(state.id,'pause');
      message('Spot preview unavailable. Select another frame or movie.');
    }
  }finally{
    group.loading=false;
    if(!current()&&spotGroups.get(state.id)===group)presentSpots(group);
  }
}
function syncSpots(state,force=false){
  const bars=spotBars(state.id);
  if(!bars.length){spotGroups.delete(state.id);return}
  let group=spotGroups.get(state.id);
  if(!group){group={};spotGroups.set(state.id,group)}
  if(!force&&group.state?.revision===state.revision)return;
  group.state=state;
  for(const bar of bars)bar.controls(state);
  presentSpots(group);
}
async function pollSpots(){
  if(spotPolling)return;
  spotPolling=true;
  try{
    while(board.querySelector('.spot-timebar:not([hidden])')){
      const response=await fetch('spot-time?since='+spotRevision,{cache:'no-store'});
      if(!response.ok)break;
      const data=await response.json();
      spotRevision=data.revision;
      for(const state of data.clocks)syncSpots(state);
      for(const id of spotGroups.keys())if(!spotBars(id).length)spotGroups.delete(id);
    }
  }catch(e){
    // A project change or editor reload can close the local endpoint.
  }finally{
    spotPolling=false;
    if(board.querySelector('.spot-timebar:not([hidden])'))setTimeout(pollSpots,250);
    else spotGroups.clear();
  }
}
function movieControls(area,image) {
  const bar=element('div','spot-timebar');
  bar.hidden=true;
  const slider=element('input','spot-time');
  slider.type='range';slider.min=1;slider.step=1;
  slider.setAttribute('aria-label','Preview time point');
  const label=element('span','spot-position');
  let shown=-1,playing=false,queued=0;
  const play=mini('▶','Play preview',()=>spotCommand(bar.clock,playing?'pause':'play'),'spot-play browse-preview');
  bar.controls=state=>{
    playing=state.playing;
    play.textContent=playing?'Ⅱ':'▶';
    play.title=playing?'Pause linked previews':'Play linked previews';
    play.setAttribute('aria-label',play.title);
    play.setAttribute('aria-pressed',String(playing));
    if(!queued)slider.value=state.frame+1;
  };
  bar.prepare=frame=>{
    if(frame===shown&&image.getAttribute('src'))return null;
    return new Promise((resolve,reject)=>{
      const next=new Image();
      next.alt=image.alt;
      next.onload=()=>resolve(next);
      next.onerror=reject;
      next.src=bar.source+'/'+frame;
    });
  };
  bar.present=(frame,next)=>{
    if(next){
      next.onload=null;next.onerror=null;
      image.replaceWith(next);image=next;
    }
    shown=frame;
    label.textContent=(shown+1)+' / '+slider.max;
    slider.setAttribute('aria-valuetext','Frame '+(shown+1)+' of '+slider.max);
    area.title='Frame '+(shown+1)+' of '+slider.max+' · Z1';
  };
  slider.addEventListener('pointerdown',e=>{e.stopPropagation();if(playing)spotCommand(bar.clock,'pause')});
  slider.addEventListener('input',()=>{
    const frame=Number(slider.value)-1;
    for(const peer of spotBars(bar.clock))peer.querySelector('input').value=frame+1;
    cancelAnimationFrame(queued);
    queued=requestAnimationFrame(()=>{
      queued=0;
      if(bar.isConnected&&!bar.hidden)spotCommand(bar.clock,'seek',frame);
    });
  });
  slider.addEventListener('keydown',e=>e.stopPropagation());
  bar.append(play,slider,label);
  bar.load=view=>{
    const key=view?.timepoints>1&&view.timeline&&view.url||null;
    if(key===bar.source)return;
    cancelAnimationFrame(queued);queued=0;
    bar.source=key;
    bar.clock=key?view.timeline:null;
    bar.hidden=!key;
    if(!key)return;
    slider.max=view.timepoints;
    bar.controls({frame:view.timepoint,playing:false});
    bar.present(view.timepoint,null);
    // The card may still be under construction. Join the existing clock after mount.
    requestAnimationFrame(()=>{
      if(!bar.isConnected||key!==bar.source)return;
      const group=spotGroups.get(bar.clock);
      if(group)syncSpots({...group.state},true);
      pollSpots();
    });
  };
  bar.current=key=>bar.source===key && image.getAttribute('src')?.startsWith(key+'/');
  return bar;
}


function updatePreview(card,n){
  const movie=card.querySelector(".spot-timebar");
  const area=card.querySelector('.preview');
  const current=progressFor(n);
  let failure=card.querySelector('.preview-error');
  if(current?.state==='Failed'){
    const detail=current.errorDetail || current.message || 'No details are available.';
    if(!failure){
      failure=element('div','preview-error');
      failure.tabIndex=0;
      failure.setAttribute('role','alert');
      const heading=n.customScript?'Script error':'Step error';
      failure.append(element('strong','',heading),element('pre','',detail));
      if(area)area.append(failure);
      else card.querySelector('.node-footer').after(failure);
      // The final traceback line usually contains the actual Python exception.
      if(n.customScript)requestAnimationFrame(()=>{failure.scrollTop=failure.scrollHeight;});
    }
    if(area){
      movie?.load(null);
      area.classList.add('failed-preview');
      area.querySelector('img').removeAttribute('src');
      area.title='Step failed · scroll for details';
      card.querySelector('.preview-nav').hidden=true;
    }
    return;
  }
  failure?.remove();
  if(!area)return;
  area.classList.remove('failed-preview');
  const image=area.querySelector('img');
  const row=testView() && model.trial.previews.find(p=>p.id===n.id);
  const view=n.bypass?null:testView() ? (row ? {url:row.photo?'preview/'+row.photo:null,name:'Test · '+row.label,
      index:0,count:1,rows:row.measurements,tableKey:model.trial.token+n.id}:null) : model.previews?.[n.id];
  const src=view?.url;
  movie?.load(view);
  const metrics=area.querySelector('.metrics');
  updateMetrics(metrics,view);
  if(!src){
    image.removeAttribute('src');
    area.title='Step preview';
  }else if(image.getAttribute('src')!==src&&!movie?.current(src)){
    image.onerror=()=>{
      if(image.getAttribute('src')!==src)return;
      image.hidden=true;
      image.nextElementSibling.hidden=false;
      image.nextElementSibling.textContent='Preview unavailable. Browse to another page or press F5.';
    };
    image.src=src;
  }
  image.hidden=!src;
  const caption=area.querySelector('small');
  caption.textContent=testView() && view?'Test':!src?'':n.kind==='EXPORT'?'Export input':n.kind==='SAVE_RESULTS'?'Saved':view.input?'Input':'Output';
  if(src && view.channel)caption.textContent+=' · '+view.channel;
  image.nextElementSibling.hidden=!!src || !metrics.hidden;
  image.nextElementSibling.classList.toggle('preview-progress',!src && current?.state==='Running');
  image.nextElementSibling.textContent=current?.state==='Running' && !src && !view?.loading?
      current.message || 'Processing…':view?.previewError?'Preview unavailable · '+view.previewError:n.bypass?'Enable step to preview':testView() && !running()?'Outside test scope':view?.loading?'Loading…':
      view?.notice || (view?.rows?'No measured objects':view?'No preview available':running()?'Waiting for output…':
      model.run?.steps?.[n.id]?.state==='Skipped'?'Step skipped':'Preview on next run');
  const strip=card.querySelector('.preview-nav');
  strip.hidden=!view || view.count<2;
  if(strip.pending && (!view || strip.runToken!==model.run?.token || (strip.sent && strip.pending===view.index+1))){
    clearTimeout(strip.delay);
    clearTimeout(strip.expiry);
    strip.pending=null;
  }
  if(!view){
    strip.querySelector('input').value='';
    strip.querySelector('.field-name').textContent='';
    return;
  }
  if(!view.timepoints)area.title=view.name+(view.plot?'':view.rows?' · n = measured objects · flags shown as percentages':' · Z1, T1 · thumbnail for display');
  const field=strip.querySelector('input');
  if(document.activeElement!==field && !strip.pending)field.value=String(view.index+1);
  field.max=view.count;
  strip.querySelector('.total').textContent='/ '+view.count;
  const title=strip.querySelector('.field-name');
  title.title=title.textContent=view.name;
  strip.querySelector('.live').hidden=view.plot||!running()||(!view.input && model.run?.steps?.[n.id]?.state!=='Running' && n.kind!=='INPUT');
  if(view.plot){
    if(view.plotWidth)schedulePlotSizes();
    field.title='Jump to result';
    field.setAttribute('aria-label','Result number');
    strip.querySelector('button').title='Previous result';
    strip.querySelector('button:nth-of-type(2)').title='Next result';
  }
  strip.querySelector('.live').setAttribute('aria-pressed',String(view.follow));
}
function previewControls(n){
  const strip=element('div','preview-nav');
  strip.hidden=true;
  const sendPage=index=>{
    const token=model.run?.token;
    strip.runToken=token;
    strip.sent=false;
    strip.pending=index+1;
    entry.value=String(index+1);
    clearTimeout(strip.delay);
    clearTimeout(strip.expiry);
    strip.delay=setTimeout(()=>{
      if(!strip.isConnected || model.run?.token!==token || !model.previews?.[n.id])return;
      // Retain the requested page until the next snapshot acknowledges it. Clicks
      // between the debounce and the next poll must advance from that page too.
      strip.sent=true;
      strip.expiry=setTimeout(()=>{
        strip.pending=null;
        if(strip.isConnected && model.previews?.[n.id])entry.value=String(model.previews[n.id].index+1);
      },3000);
      command('preview',n.id,index);
    },100);
  };
  const move=delta=>{
    const v=model.previews?.[n.id];
    if(!v?.count)return;
    const start=strip.pending!=null?strip.pending-1:v.index;
    sendPage((start+delta+v.count)%v.count);
  };
  const entry=element('input');
  entry.type='text';entry.inputMode='numeric';
  entry.addEventListener('input',()=>{entry.value=entry.value.replace(/[^0-9]/g,'');});
  entry.setAttribute('aria-label','Image number');
  entry.title='Jump to image · linked previews';
  entry.addEventListener('pointerdown',e=>e.stopPropagation());
  entry.addEventListener('click',e=>e.stopPropagation());
  entry.addEventListener('keydown',e=>{e.stopPropagation();if(e.key==='Enter')entry.blur()});
  entry.addEventListener('change',()=>{
    const v=model.previews?.[n.id];
    if(!v?.count)return;
    const number=Number(entry.value);
    sendPage(Number.isFinite(number)&&number>0?Math.min(v.count,Math.round(number))-1:v.index);
  });
  const live=mini('Live','Follow the latest completed field',()=>command('preview',n.id,-1),'live browse-preview');
  strip.append(mini('‹','Previous image',()=>move(-1),'browse-preview'),entry,element('span','total'),
    mini('›','Next image',()=>move(1),'browse-preview'),live,element('span','field-name'));
  return strip;
}
// The previous single-image preview occupied 135px plus a 5px bottom gap.
function previewHeight(box){return (140+box.extra)+'px';}
function addControls(card,n){
  const box=boxFor(n);
  const controls=element('div','node-tools');
  const group=n.group;
  if(group){
    controls.append(mini(n.fold?'Expand':'Collapse','Subworkflow · '+group.title,()=>command('group','toggle',n.id)),
        mini('Ungroup','Keep the steps as individual blocks',()=>command('group','ungroup',n.id)));
  }
  if(!n.fold){
    const canPreview=n.kind!=='OMERO_RESULTS';
    if(canPreview) {
      const eye=button('eye',box.preview?'Hide preview':'Show preview',()=>command('box',n.id,!box.preview,boxFor(n).width,boxFor(n).extra),'mini eye');
      eye.setAttribute('aria-pressed',String(box.preview));
      card.append(eye);
    }
    if(box.preview){
      const area=element('div','preview');
      const photo=element('img');photo.alt=n.kind==='EXPORT'?'Export input':'Last output · '+n.label;
      area.title='Step preview';
      const metrics=element('div','metrics');
      metrics.hidden=true;
      area.append(photo,element('span'),element('small'),metrics);
      const frame=element('div','preview-frame');
      frame.style.height=previewHeight(box);
      frame.append(area);
      if(n.kind==='SPOT_DETECTION'||n.kind==='SPOT_TRACKING')frame.append(movieControls(area,photo));
      frame.append(previewControls(n));
      card.append(frame);
    }else{
      const gap=element('div','extension-space');gap.style.height=box.extra+'px';card.append(gap);
    }
    function resize(handle,dir){
      handle.addEventListener('dblclick',()=>command('box',n.id,box.preview,width,0));
      handle.addEventListener('pointerdown',e=>{
        if(e.button!==0)return;
        e.preventDefault();e.stopPropagation();
        if(shaping)cancelShape();
        handle.setPointerCapture(e.pointerId);
        shaping={dir,box:boxFor(n),n,card,x:e.clientX,y:e.clientY,height:card.offsetHeight,
          pointerId:e.pointerId,handle};
        handle.addEventListener('lostpointercapture',cancelShape,{once:true});
      });
    }
    for(const dir of ['n','ne','e','se','s','sw','w','nw']){
      const handle=element('span','resize '+dir);
      handle.addEventListener('click',e=>e.stopPropagation());
      resize(handle,dir);
      card.append(handle);
    }
  }
  if(controls.childElementCount)card.append(controls);
}
function routePin(e,index,insert){
  const pin=mini('',insert?'Drag to add a routing point':'Drag to move · double-click to remove',()=>{},'route '+(insert?'new-point':'point'));
  pin.edge=e;
  pin.style.setProperty('--pin',e.color);
  pin.addEventListener('pointerdown',ev=>{
    if(running()||model.historical||ev.button!==0)return;
    ev.preventDefault();pin.setPointerCapture(ev.pointerId);
    const at=insert ? e.points.slice(0,index).filter(p=>e.anchors.includes(p)).length : index;
    shaping={edge:e,insert,index:at,pin,x:ev.clientX,y:ev.clientY,
      initial:e.anchors.slice(),cards:visibleCards(cardHeights())};
    pin.addEventListener('lostpointercapture',cancelShape,{once:true});
  });
  if(!insert)pin.addEventListener('dblclick',()=>{
    if(!model.historical && !running())command('route',routeKey(e),e.anchors.filter((p,i)=>i!==index));
  });
  board.append(pin);
  return pin;
}
function place(el,p){
  el.style.left=p.x+'px';el.style.top=p.y+'px';
}
function shapeMove(e){
  const s=shaping;
  if(!s)return;
  const dx=Math.round((e.clientX-s.x)/zoom),dy=Math.round((e.clientY-s.y)/zoom);
  if(!s.moved && Math.hypot(e.clientX-s.x,e.clientY-s.y)<3)return;
  if(s.edge){
    const p=intrinsic(e);
    const restrict=v=>snapGrid.checked?snap(v,0,9000):Math.min(9000,Math.max(0,v));
    const point={x:restrict(p.x),y:restrict(p.y)};
    const requested=s.initial.slice();
    requested.splice(s.index,s.insert?0:1,point);
    const edge=s.edge;
    s.requested=requested;
    s.path=routeVia(edge.origin,edge.targetPoint,requested,s.cards,
      (edge.from.parentBlock||edge.from).id,(edge.to.parentBlock||edge.to).id);
    s.pin.classList.toggle('invalid',!s.path);
    place(s.pin,point);
  }else{
    // Never resize a live WebKit preview just to measure a pointer position.
    // The status, controls and preview frame have stable heights.
    const measure=()=>s.height-s.box.extra;
    const next=resizeBox({x:s.n.x,y:s.n.y,...s.box,height:s.height},s.dir,dx,dy,
      snapGrid.checked && !running(),measure);
    if(s.width===next.width && s.extra===next.extra && s.left===next.left && s.top===next.top)return;
    s.width=next.width;s.extra=next.extra;s.left=next.left;s.top=next.top;
    // Resize an outline only. Resampling a large WebKit texture for every
    // pointer event can stall the renderer on high-DPI displays.
    if(!s.outline){
      s.outline=element('div','size-outline');
      s.caption=element('span');
      s.outline.append(s.caption);
      board.append(s.outline);
    }
    const h=next.height;
    s.outline.style.transform='translate('+s.left+'px,'+s.top+'px)';
    s.outline.style.width=s.width+'px';
    s.outline.style.height=h+'px';
    s.caption.textContent=s.width+' × '+h;
  }
  s.moved=true;
  if(s.edge)paint();
}
function cancelShape(){
  if(!shaping)return;
  const s=shaping;
  shaping=null;
  if(s.frame)cancelAnimationFrame(s.frame);
  s.outline?.remove();
  s.pin?.classList.remove('invalid');
  if(s.handle?.hasPointerCapture(s.pointerId))s.handle.releasePointerCapture(s.pointerId);
  paint();
}
viewport.addEventListener('pointermove',event=>{
  const s=shaping;
  if(!s)return;
  if(s.edge){shapeMove(event);return;}
  if(event.pointerId!==s.pointerId)return;
  // Some Windows drivers lose the final mouse-up outside the WebView.
  if(event.pointerType==='mouse' && !(event.buttons&1)){cancelShape();return;}
  s.latest={clientX:event.clientX,clientY:event.clientY};
  if(!s.frame)s.frame=requestAnimationFrame(()=>{
    s.frame=0;
    if(shaping===s && s.latest){shapeMove(s.latest);s.latest=null;}
  });
});
window.addEventListener('pointerup',event=>{
  const s=shaping;
  if(!s || (s.handle && s.pointerId!==event.pointerId))return;
  if(s.frame)cancelAnimationFrame(s.frame);
  if(s.latest)shapeMove(s.latest);
  shaping=null;
  s?.outline?.remove();
  if(!s?.moved)return;
  if(s.edge){
    s.pin.classList.remove('invalid');
    if(!s.path){
      message('No clear path through this point. Drop it in open space or remove a bend.');
    }else{
      // Keep the accepted geometry between release and the next Java snapshot.
      s.edge.points=s.path;
      s.edge.savedPoints=s.requested;
      s.edge.lastGeometry=null;
      command('route',routeKey(s.edge),s.requested);
    }
    paint();
  }
  else if(running()) command('box',s.n.id,s.box.preview,s.width,s.extra);
  else command('box',s.n.id,s.box.preview,s.width,s.extra,s.left,s.top);
});
window.addEventListener('pointercancel',cancelShape,true);
document.addEventListener('visibilitychange',()=>{if(document.hidden)cancelShape();});
window.addEventListener('blur',cancelShape);
document.addEventListener('keydown',e=>{if(e.key==='Escape')cancelShape();});
document.addEventListener('keydown',e=>{
  if(typing(e) || e.defaultPrevented)return;
  if(e.key==='Escape'){
    if(marquee||drag||pan)cancelGestures();
    else selectSteps([]);
  }
  if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='g'&&!drag&&!marquee){e.preventDefault();grouping.click();}
});


// Only geometry and IDs cross the web view boundary. The Java editor owns the
// actual selection snapshot so scripts, model paths and options stay private.
let copiedBox=null,copyRequest=null;
function selectionBox(){
  const heights=cardHeights();
  const members=nodes.filter(n=>picked.has((n.parentBlock||n).id));
  if(!members.length)return null;
  const x=Math.min(...members.map(n=>n.x)),y=Math.min(...members.map(n=>n.y));
  return {x,y,ids:members.map(n=>n.id),spanX:Math.max(...members.map(n=>n.x-x)),
    spanY:Math.max(...members.map(n=>n.y-y)),w:Math.max(...members.map(n=>n.x-x+cardWidth(n))),
    h:Math.max(...members.map(n=>n.y-y+(heights.get(n.id)||160)))};
}
function canEditSteps(){
  return model && !running() && !model.historical && !drag && !wire && !shaping && !marquee;
}
async function editSelection(action,point){
  if(!canEditSteps())return;
  const box=action==='paste'?copiedBox:selectionBox();
  if(!box)return;
  if(action==='copy'){
    copiedBox=box;
    copyRequest=command('copy-selection',box.ids);
    message('Copied '+box.ids.length+(box.ids.length===1?' step':' steps')+' · Ctrl+V to paste');
  }else if(action==='delete'){
    command('delete-selection',box.ids);
  }else{
    if(action==='paste' && copyRequest)await copyRequest;
    if(!canEditSteps())return;
    const pos=pastePosition(box,visibleCards(cardHeights()),snapGrid.checked,point);
    command(action+'-selection',action==='paste'?[]:box.ids,pos.x,pos.y,snapGrid.checked);
  }
}

const stepMenu=element('div','step-menu');
stepMenu.hidden=true;
stepMenu.setAttribute('role','menu');
document.body.append(stepMenu);
function closeStepMenu(){stepMenu.hidden=true;}
function showStepMenu(event){
  const card=event.target.closest('.node');
  const node=card && nodes.find(n=>n.id===card.dataset.node);
  if(!node && ![board,surface].includes(event.target))return;
  event.preventDefault();
  if(!canEditSteps())return;
  if(node && !picked.has(node.id))selectSteps([node.id]);
  hideDataTip();
  stepMenu.replaceChildren();
  const option=(label,key,run,ok=true)=>{
    const item=button('',label,()=>{closeStepMenu();run();},'menu-item');
    item.setAttribute('role','menuitem');
    item.append(element('span','',label),element('kbd','',key));
    item.disabled=!ok;
    stepMenu.append(item);
  };
  if(node){
    if(!node.fold){
      option(node.kind==='INPUT'?'Choose images…':'Settings…','',()=>command('configure',node.id),
        !card.querySelector('.settings')?.disabled);
      const eye=card.querySelector('.eye');
      if(eye)option(eye.title,'',()=>eye.click(),!eye.disabled);
      const bypass=card.querySelector('.bypass');
      if(bypass)option(bypass.title,'',()=>bypass.click(),!bypass.disabled);
    }
    if(node.group){
      option(node.fold?'Expand group':'Collapse group','',()=>command('group','toggle',node.id));
      option('Ungroup','',()=>command('group','ungroup',node.id));
    }else if(picked.size>1)option('Group selected steps','Ctrl+G',()=>grouping.click(),!grouping.disabled);
    stepMenu.append(element('hr'));
    option('Copy','Ctrl+C',()=>editSelection('copy'));
  }
  const point=node?null:intrinsic(event);
  option('Paste','Ctrl+V',()=>editSelection('paste',point),!!copiedBox);
  if(node){
    option('Duplicate','Ctrl+D',()=>editSelection('duplicate'),node.kind!=='INPUT'||picked.size>1);
    stepMenu.append(element('hr'));
    option(picked.size>1?'Delete selected steps…':'Delete step…','Delete',()=>editSelection('delete'),node.canRemove!==false || picked.size>1);
  }
  if(node && picked.size>1)stepMenu.prepend(element('div','menu-count',picked.size+' steps selected'));
  stepMenu.hidden=false;
  stepMenu.style.left=Math.max(4,Math.min(event.clientX,window.innerWidth-stepMenu.offsetWidth-5))+'px';
  stepMenu.style.top=Math.max(4,Math.min(event.clientY,window.innerHeight-stepMenu.offsetHeight-5))+'px';
  stepMenu.querySelector('button:enabled')?.focus({preventScroll:true});
}
// JavaFX disables the built-in WebKit context menu. Pointer down also works
// on runtimes that suppress the contextmenu event altogether.
viewport.addEventListener('pointerdown',e=>{if(e.button===2)showStepMenu(e);},true);
viewport.addEventListener('contextmenu',e=>{e.preventDefault();if(stepMenu.hidden)showStepMenu(e);});
stepMenu.addEventListener('contextmenu',e=>e.preventDefault());
document.addEventListener('pointerdown',e=>{if(!stepMenu.contains(e.target))closeStepMenu();},true);
viewport.addEventListener('scroll',closeStepMenu);
window.addEventListener('resize',closeStepMenu);
window.addEventListener('blur',closeStepMenu);
document.addEventListener('keydown',e=>{
  if(!stepMenu.hidden){
    if(e.key==='Escape'){e.preventDefault();closeStepMenu();return;}
    if(e.key==='Tab'){closeStepMenu();return;}
    if(['ArrowDown','ArrowUp'].includes(e.key)){
      e.preventDefault();
      const items=[...stepMenu.querySelectorAll('button:enabled')];
      const next=items.indexOf(document.activeElement)+(e.key==='ArrowDown'?1:-1);
      items[(next+items.length)%items.length]?.focus();
      return;
    }
  }
  if(!canEditSteps() || typing(e) || e.altKey || e.shiftKey || e.target.closest?.('aside') ||
     window.getSelection()?.toString())return;
  const action=e.ctrlKey||e.metaKey?({c:'copy',v:'paste',d:'duplicate'})[e.key.toLowerCase()]:
    e.key==='Delete'?'delete':null;
  if(!action || (action==='paste'?!copiedBox:!picked.size))return;
  e.preventDefault();
  closeStepMenu();
  if(!e.repeat)editSelection(action);
},true);

// The sidebar shares the editor state. Only the Test panel can request a temporary run.
let panel='steps', formKey='', previousVersion, lastReview='', lastInspector='', lastTrial='';
const ui=id=>document.getElementById(id);
const tabs=[...document.querySelectorAll('#switcher button')];
function panelTo(target){
  if(panel==='trial' && target!=='trial')command('test-panel',false);
  panel=target;
  if(panel==='trial')command('test-panel',true);
  document.body.dataset.panel=panel;
  for(const tab of tabs){
    const active=tab.dataset.panel===panel;
    tab.setAttribute('aria-pressed',String(active));ui(tab.dataset.panel).hidden=!active;
  }
  check.setAttribute('aria-expanded',String(panel==='checks'));
  if(model?.trial)for(const card of board.querySelectorAll('.node'))update(card,nodes.find(n=>n.id===card.dataset.node));
  refreshPanels();
  document.querySelector('aside').scrollTop=0;
}
tabs.forEach((tab,i)=>{
  const mark=pictogram(['pixels','settings','check','play'][i],15);
  tab.prepend(mark);
  tab.setAttribute('aria-label',tab.textContent);
  tab.addEventListener('click',()=>panelTo(tab.dataset.panel));
});
const inspectLabels={DATA:'Data',IMAGES:'Images',MEASUREMENTS:'Measurements',OBJECTS:'Objects',RESULTS:'Results'};
function titleBox(text){return element('h3','side-title',text);}
function action(text,fn,primary=false){
  const item=element('button',primary?'mini primary':'mini',text);
  item.addEventListener('click',fn);
  return item;
}
function pair(key,value){
  const row=element('div','kv');
  row.append(element('span','',key),element('b','',String(value)));return row;
}
function quantity(n){
  return Number(n).toLocaleString('en-US');
}
function timingPanel(target,m){
  if(!m)return;
  target.append(titleBox(runView()?'Run details':model.historical?'Saved run':'Last saved run'));
  const box=element('div','run-facts');
  for(const [key,label] of Object.entries({received:'Input images',images:'Output images',objects:'Objects',columns:'Measurement columns',results:'Result files',files:'Files on disk',emptyFrames:'Frames without detections'})){
    if(m[key]!=null)box.append(pair(label,quantity(m[key])));
  }
  if(m.bytes)box.append(pair('On disk',bytes(m.bytes)));
  if(m.archiveBytes)box.append(pair('Result archive',bytes(m.archiveBytes)));
  if(m.seconds!=null)box.append(pair('Elapsed',duration(m.seconds)));
  target.append(box);
  if(m.objects===0)target.append(element('p','check-note','No objects were recorded for this step. Check the input and selection.'));
  if(m.note)target.append(element('p','check-note',m.note));
  if(m.otherBranches)target.append(element('p','check-note','This step combines different image sets. Check which branch supplied each input.'));
  if(m.tracks){
    target.append(titleBox('Track quality'));
    for(const [key,label] of Object.entries({tracks:'Tracks',short:'Short (≤3 frames)',gaps:'Gaps',early:'Early ends',jumps:'Large jumps'}))
      target.append(pair(label,quantity(m.tracks[key])));
    target.append(element('p','step-detail','See Track quality in Results for track IDs, frames and jump thresholds. Early ends exclude divisions.'));
  }
  if(m.spectral){
    target.append(titleBox('Spectral validation'));
    const fmt=v=>v==null?'—':Number(v).toFixed(3);
    for(const test of m.spectral.slice(0,8)){
      const info=element('details','qc-detail');
      info.open=m.spectral.length<=2;
      info.append(element('summary','',test.source+' → '+test.target),element('p','mono',test.file),
       pair('Slope before → after',fmt(test.slopeBefore)+' → '+fmt(test.slopeAfter)),
       pair('Offsets',fmt(test.backgroundSource)+' / '+fmt(test.backgroundTarget)),
       pair('Target clipped',fmt(test.clippedPercent)+'%'),pair('Pixels',quantity(test.pixels)));
      target.append(info);
    }
    target.append(element('p','step-detail','Fit plane, up to 8 pairs. A slope can reflect real co-localization. Full data in the unmixing JSON.'));
  }
  if(m.seconds>0){
    target.append(titleBox('Time by phase'));
    const bar=element('div','time-meter');
    target.append(bar);
    let accounted=0;
    for(const [k,v,color] of [['read','Open input','#70c1ec'],['processing','Processing','#42ba98'],['measure','Measurements','#dfac48'],['write','Write / stream','#c884dd'],['other','Other','#879e9c']]){
      const seconds=k==='other'?Math.max(0,m.seconds-accounted):m[k];
      if(!(seconds>0))continue;
      accounted+=seconds;
      const strip=element('span');strip.style.width=(100*seconds/m.seconds)+'%';strip.style.background=color;
      bar.append(strip);
      const item=pair(v,duration(seconds));item.style.borderLeft='3px solid '+color;item.style.paddingLeft='7px';
      target.append(item);
    }
    if(m.overlap>0)target.append(pair('Measurements, total',duration(m.measurementWall)),
       pair('Overlapped with next image',duration(m.overlap)),element('p','step-detail','The bar counts overlapping time once, under processing.'));
    target.append(element('p','step-detail','Processing includes any reading, measurement and writing the adapter does not time separately. Other includes workflow overhead.'));
  }
}
function duration(sec){return sec<1?Math.round(sec*1000)+' ms':sec.toFixed(2)+' s';}
function exportPlan(target,n){
  target.append(titleBox('Export preview'));
  const config=model.inspector||{};
  for(const [k,v] of Object.entries({images:'OME-Zarr pixels',annotations:'Annotation labels + index CSV',detectionLabels:'Detection labels + index CSV',annotationMeasurements:'annotation-measurements.csv',detectionMeasurements:'detection-measurements.csv'})){
    if(Object.entries(config).some(([key,val])=>key.replace(/ /g,'').toLowerCase()===k.toLowerCase() && String(val)==='true'))target.append(element('p','export-choice',v));
  }
  target.append(element('p','export-choice','summary.json · workflow-run.json'));
  const p=model.audit?.exports?.[n.id];
  if(p){
    target.append(pair('Input images ≈',quantity(p.inputs)),pair('Image stores ≈',quantity(p.stores)),pair('Label layers ≈',quantity(p.layers)),pair('CSV tables ≈',quantity(p.tables)),
      pair('Uncompressed ≈',bytes(p.pixels+p.labels+p.csv)),pair('Project space free',bytes(model.audit.free)));
    if(p.provisional)target.append(element('p','step-detail','CSV sizes depend on objects created during processing.'));
  }
  target.append(element('p','step-detail','Assumes 4 bytes per pixel or label, before compression and pyramids. Empty layers and tables may be omitted. Cropping can change the totals.'));
  const button=action(model.auditing?'Checking…':'Estimate export',()=>command('check-inputs'),true);
  button.disabled=running()||model.auditing;target.append(button);
}
function inspect(){
  const target=ui('inspector'), n=nodes.find(x=>x.id===model.selection);
  const state=runView();
  const metrics=state?.metrics||model.historicalMetrics||{};
  const stamp=JSON.stringify([model.selection,model.key,model.inspector,model.earlierRun,state?.steps?.[model.selection],state?.state,model.imageCount,metrics,model.auditing,model.audit?.exports]);
  if(lastInspector===stamp)return;
  lastInspector=stamp;target.replaceChildren();
  if(!n){target.append(titleBox('Inspector'),element('p','','Select a step on the canvas to review its settings and connections.'));return;}
  const heading=element('div','inspector-head');
  heading.append(pictogram(kinds[n.kind][1],28),element('h2','',n.label));
  target.append(heading,element('p','mono',n.id));
  const buttons=element('div','side-actions');
  const settings=action(n.kind==='INPUT'?'Choose images':'Settings',()=>command('configure',n.id),true);
  settings.disabled=running()||n.missing;
  buttons.append(settings,action('Help',()=>command('guide',n.id)));
  if(!n.kind.match(/^(INPUT|HCS_PLATE)$/)&& !model.historical)buttons.append(action('Test to here',()=>{
    panelTo('trial');ui('test-until').value=n.id;
  }));
  if(n.bypass)for(const button of buttons.children)button.disabled=true;
  target.append(buttons);
  target.append(pair('Status',labelStatus(n)));
  const info=progressFor(n);
  if(info?.message)target.append(element('p','step-detail',info.message));
  if(n.kind==='EXPORT')exportPlan(target,n);
  timingPanel(target,metrics[n.id]);
  for(const problem of n.issues)target.append(element('p','check-note',problem.message));
  if(metrics[n.id]?.missingMeasurementValues){
    target.append(element('p','check-note',quantity(metrics[n.id].missingMeasurementValues)+
      ' objects skipped · missing or non-finite '+(n.requiredMeasurement||'measurement')));
  }
  for(const output of [false,true]){
    target.append(titleBox(output?'Outputs':'Inputs'));
    const sockets=output?n.outputs:n.inputs;
    if(!Object.keys(sockets).length)target.append(element('p','',output?'End of this branch':'Workflow source'));
    for(const kind of Object.keys(sockets)){
      const links=model.displayLinks.filter(l=>(output?l.source:l.target)===n.id && l.kind===kind);
      const label=element('div','link-row');
      label.dataset.type=kind;
      label.append(element('b','',inspectLabels[kind]));
      const list=element('div');
      if(!links.length)list.textContent=output&&!visiblePorts(n.activeOutputs).includes(kind)?'Inactive':'—';
      for(const l of links){
        const id=output?l.target:l.source;
        const dest=nodes.find(v=>v.id===id);
        list.append(action(dest.label+' · '+dest.id,()=>locate(dest)));
        const info=linkInfo(l);
        list.append(element('div','data-status',info.status),infoRows(info));
        const delta=metrics[l.target]?.otherBranches?.[l.source];
        if(delta)list.append(element('div','route-count',quantity(delta)+' more via other inputs'));
      }
      label.append(list);target.append(label);
    }
  }
  target.append(titleBox('Parameters'));
  if(n.kind==='INPUT')for(const entry of model.imageChoices)target.append(pair('Image',entry.name));
  if(n.kind==='HCS_PLATE')target.append(pair('Selected wells',n.wellChoices.join(', ')));
  if(n.keepOutputInProject!==undefined)target.append(pair('Keep in project',n.keepOutputInProject?'Yes':'No'));
  const params=Object.entries(model.inspector||{});
  if(!params.length)target.append(element('p','',n.configured?'Using defaults.':'No parameters saved yet.'));
  for(const [k,v] of params)target.append(pair(k,v));
}
function issueRow(issue){
  const node=nodes.find(n=>n.id===issue.step);
  const button=element(node?'button':'div','check-row');
  button.dataset.level=issue.level;
  const box=element('span');
  if(node){
    button.append(pictogram(kinds[node.kind][1],20));box.append(element('strong','',node.label));
    button.onclick=()=>locate(node);
  }
  box.append(element('span','',issue.message));button.append(box);
  return button;
}
function bytes(n){
  if(!n)return '—';
  const unit=Math.min(4,Math.max(0,Math.floor(Math.log(n)/Math.log(1024))));
  return (n/1024**unit).toFixed(1)+' '+['B','KiB','MiB','GiB','TiB'][unit];
}
ui('audit').onclick=()=>command(model.auditing?'cancel-check':'check-inputs');
function review(){
  const report=model.audit, pane=ui('findings');
  ui('audit').textContent=model.auditing?'Cancel':'Check inputs';
  ui('audit').disabled=running();
  const stamp=JSON.stringify(report)||'-';
  if(stamp===lastReview)return;
  lastReview=stamp;pane.replaceChildren();
  if(!report){pane.append(element('p','','Read saved image metadata and model paths. Sample saturation where requested. No changes are written.'));return;}
  if(!report.rows){pane.append(element('p','step-detail',report.status));return;}
  if(report.fieldCount)pane.append(pair('Planned fields',report.fieldCount),element('p','step-detail','Volumes use the dimensions of one representative field per well, weighted by the selected fields and replicates.'));
  const concerns=report.rows.filter(row=>row.findings.some(f=>f.level!=='note'));
  pane.append(pair('Checked',report.rows.length),pair('Images to review',concerns.length),pair('Uncompressed input',bytes(report.inputBytes)),pair('Image outputs ≈',bytes(report.outputBytes)),pair('Project space free',bytes(report.free)),pair('Largest plane · float',bytes(report.planeBytes)),pair('Java heap limit',bytes(report.maxHeap)));
  pane.append(element('p','','Estimates exclude temporary files, compression, pyramids and models. Labels use 4 bytes per pixel. GPU requirements depend on the backend.'));
  for(const issue of report.common)pane.append(issueRow(issue));
  const list=element('div','audit-list');
  const filter=element('input');filter.type='search';filter.placeholder='Filter by image or issue…';
  filter.setAttribute('aria-label','Filter input review');filter.className='review-filter';
  filter.oninput=()=>{for(const child of list.children)child.hidden=!child.textContent.toLowerCase().includes(filter.value.toLowerCase());};
  if(report.rows.length>3)pane.append(filter);
  for(const row of report.rows){
    const block=element('details','audit-item');
    const warnings=row.findings.filter(f=>f.level!=='note');
    const summary=element('summary','',row.name);
    summary.dataset.level=warnings.some(f=>f.level==='error')?'error':warnings.length?'warning':'ok';
    block.open=report.rows.length===1;
    block.append(summary,element('p','',row.details));
    for(const issue of row.findings)block.append(issueRow(issue));
    if(!row.findings.length)block.append(element('p','','No input issues found.'));
    list.append(block);
  }
  pane.append(list);
}
function options(control,entries){
  const selected=control.value;
  control.replaceChildren();
  for(const [id,title] of entries){
    const option=element('option','',title); option.value=id;
    control.append(option);
  }
  if(entries.some(e=>e[0]===selected))control.value=selected;
}
let trialToken;
ui('test-edit').onclick=()=>{
  ui('trial-fields').hidden=false;ui('test-edit').hidden=true;
  ui('test-recap').textContent='';
};
function trialForm(){
  const source=ui('test-source'),sample=ui('test-image');
  const sources=nodes.filter(n=>['INPUT','HCS_PLATE'].includes(n.kind));
  const key=JSON.stringify([model.editorVersion,sources.map(n=>[n.id,n.wellChoices]),model.imageChoices,nodes.map(n=>[n.id,n.customScript])]);
  if(key!==formKey){
    formKey=key;
    options(source,sources.map(n=>[n.id,n.label+' · '+n.id]));
    ui('source-picker').hidden=sources.length===1;
    const input=sources.find(n=>n.id===source.value),plate=input?.kind==='HCS_PLATE';
    ui('input-kind').textContent=plate?'Well · all selected replicates':'Project image';
    options(sample,plate?(input.wellChoices||[]).map(id=>[id,id]):model.imageChoices.map(e=>[e.id,e.name]));
    ui('scope').hidden=!!plate;
    options(ui('test-until'),[['','All eligible steps'],...nodes.filter(n=>!n.bypass&&!sources.includes(n)).map(n=>[n.id,n.label+' · '+n.id])]);
    ui('scripts-option').hidden=!nodes.some(n=>n.customScript);
    ui('test-scripts').checked=false;
  }
  if(trialToken!==model.trial?.token){
    trialToken=model.trial?.token;
    ui('trial-fields').hidden=!!trialToken;
    ui('test-edit').hidden=!trialToken;
    ui('test-recap').textContent=trialToken?[sample.selectedOptions[0]?.textContent,ui('test-until').selectedOptions[0]?.textContent].join(' · '):'';
  }
  ui('test-edit').disabled=running();
  ui('trial-fields').disabled=running();
  ui('test-go').disabled=!!model.historical||(!model.trial?.busy && (running()||!sample.value));
  ui('test-go').textContent=model.trial?.busy?'Stop test':!sample.value?'Choose inputs in Steps':model.trial?'Run new test':'Run test';
}
ui('test-source').onchange=()=>{formKey='';trialForm();};
ui('test-region').onchange=()=>{ui('crop').hidden=ui('test-region').value!=='custom';};
ui('test-close').onclick=()=>panelTo('steps');
ui('test-go').onclick=()=>{
  if(model.trial?.busy){command('test-stop');return;}
  const value=id=>ui('test-'+id).value;
  const mode=value('region');
  const req={source:value('source'),entry:value('image'),well:value('image'),until:value('until'),
        x:0,y:0,width:0,height:0,first:1,last:0,scripts:ui('test-scripts').checked};
  if(!ui('scope').hidden){
    if([...ui('trial-fields').querySelectorAll('input[type=number]')].some(control=>!control.closest('[hidden]')&&!control.checkValidity())){message('Check the frame range and crop dimensions.');return;}
    req.first=Number(value('start'));req.last=Number(value('end'));
    if(!req.first||req.last && req.last<req.first){message('Check the frame interval.');return;}
    if(mode==='selected'){
      if(!model.roi || model.roi.entry!==req.entry){message('Select an area annotation on this image and reopen Test.');return;}
      Object.assign(req,model.roi);
    }else if(mode==='custom'){
      for(const key of ['x','y','width','height'])req[key]=Number(value(key));
      if(!req.width||!req.height){message('Enter a positive crop size.');return;}
    }else if(mode!=='full'){
      req.x=req.y=-1;req.width=req.height=Number(mode);
    }
  }
  command('test',req);
};
function comparison(row){
  const area=ui('compare-images');area.replaceChildren();
  const source=model.trial.previews.find(p=>p.photo);
  for(const item of [source,row]){
    const box=element('div');const image=element('img');
    image.src='preview/'+item.photo;image.alt=item.label;
    box.append(element('strong','',item.label),image);area.append(box);
  }
  ui('compare').hidden=false;ui('end-compare').focus();
}
function closeCompare(){ui('compare').hidden=true;}
ui('end-compare').onclick=closeCompare;
ui('compare').onclick=e=>{if(e.target===ui('compare'))closeCompare();};
document.addEventListener('keydown',e=>{if(e.key==='Escape')closeCompare();});
function trialOutput(){
  const result=model.trial,area=ui('test-output');
  const stamp=result?JSON.stringify([result.token,result.busy,result.stale,result.detail,result.previews.length,result.results]):'-';
  if(stamp===lastTrial)return;
  lastTrial=stamp;area.replaceChildren();
  if(!result)return;
  const current=Object.entries(result.steps||{}).find(([id,p])=>p.state==='Running');
  area.append(element('p','step-detail',current?current[1].message:result.detail||result.state));
  if(result.stale)area.append(element('p','check-note','These previews belong to an earlier edit. Run a new test to update them.'));
  if(result.excluded.length)area.append(element('p','check-note','Skipped · '+result.excluded.join(', ')));
  if(!result.busy){
    if(result.output)area.append(action('Test folder',()=>command('test-folder')));
    area.append(action('Clear test',()=>command('test-clear')));
  }
  const previews=[...result.previews].reverse();
  if(result.scope && ui('trial-fields').hidden)ui('test-recap').textContent=result.scope;
  const overlay=previews.findIndex(p=>p.photo && p.detections && !result.results?.includes(p.id));
  if(overlay>0)previews.unshift(previews.splice(overlay,1)[0]);
  for(const row of previews){
    const el=element('section','test-preview');
    el.append(element('strong','',row.label));
    const count=(n,key)=>n+' '+key+(n===1?'':'s');
    if(row.detections || row.annotations || row.images>1)el.append(element('p','',count(row.detections,'detection')+' · '+count(row.annotations,'annotation')+(row.images>1?' · first of '+row.images+' images':'')));
    if(row.photo){
      const img=element('img');img.src='preview/'+row.photo;img.alt=row.label;
      const view=action('',()=>comparison(row));view.className='compare-link';view.title='Compare with input';
      view.append(img);el.append(view);
    }
    for(const measurement of row.measurements)el.append(pair(measurement.name,Number(measurement.mean.toPrecision(4))));
    if(result.results?.includes(row.id)&&!result.busy)el.append(action('Results',()=>command('test-result',row.id)));
    area.append(el);
  }
}
function refreshPanels(){
  if(!model)return;
  if(previousVersion!==model.editorVersion){
    previousVersion=model.editorVersion;
    for(const key of ['start','end','x','y','width','height'])ui('test-'+key).value=ui('test-'+key).defaultValue;
    ui('test-region').value='full';ui('crop').hidden=true;
    if(panel!=='steps'){panelTo('steps');return;}
  }
  if(panel==='inspector')inspect();
  const reviewCount=(model.audit?.rows||[]).filter(row=>row.findings.some(f=>f.level!=='note')).length+
        (model.audit?.common||[]).filter(f=>f.level==='error').length;
  ui('audit').title=reviewCount?reviewCount+' input issues to review':'Read input metadata and check resources';
  document.querySelector('[data-panel="checks"]').classList.toggle('has-warnings',reviewCount>0);
  if(panel==='checks')review();
  if(panel==='trial'){trialForm();trialOutput();}
}
panelTo('steps');


poll();

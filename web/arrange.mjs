// Input cards are in stable workflow order. Hidden group members use their visible anchor.
export function sizeFor(box) {
  return box.preview ? {preview:true,width:Math.max(320,box.width),extra:Math.max(72,box.extra)}
                     : {preview:false,width:219,extra:0};
}

function columns(cards, links, limit) {
  const depths=new Map(), outgoing=new Map(), incoming=new Map();
  for (const {from,to} of links) {
    if (!incoming.has(to)) incoming.set(to,new Set());
    if (!outgoing.has(from)) outgoing.set(from,new Set());
    incoming.get(to).add(from);
    outgoing.get(from).add(to);
  }
  const levels=[];
  for (const card of cards) {
    const parents=incoming.get(card.id)||[];
    const depth=Math.max(0,...Array.from(parents,id=>(depths.get(id)??-1)+1));
    depths.set(card.id,depth);
    (levels[depth]??=[]).push(card);
  }
  // Keep a fork separate. Stack short linear chains, and place peers at the same depth together.
  const result=[];
  let chain=null;
  for (const peers of levels) {
    const id=peers[0].id;
    const linear=peers.length===1 && (outgoing.get(id)?.size||0)<=1;
    if (linear && chain && chain.length<limit && incoming.get(id)?.has(chain.at(-1).id)) {
      chain.push(peers[0]);
    } else {
      for (let i=0;i<peers.length;i+=limit) result.push(peers.slice(i,i+limit));
      chain=linear?result.at(-1):null;
    }
  }
  return result;
}

function pack(grid,rows,gapX,gapY) {
  const placed=[];
  let x=38,y=38;
  for (const stripe of grid) {
    let extent=0;
    for (const c of stripe) {
      placed.push({...c,x,y});
      extent=Math.max(extent,rows?c.h:c.w);
      if (rows) x+=c.w+gapX; else y+=c.h+gapY;
    }
    if (rows) {x=38;y+=extent+gapY;}
    else {y=38;x+=extent+gapX;}
  }
  return placed;
}

// Direct links use the canvas's cubic curve. Check its vertical span inside each intervening card.
function blocked(a,b,cards) {
  const dx=b.x-a.x;
  if (dx<=0) return true;
  const pull=Math.min(dx,Math.max(38,dx/2));
  function yAt(x) {
    let lo=0,hi=1;
    for(let i=0;i<16;i++){
      const t=(lo+hi)/2, u=1-t;
      const at=a.x+3*u*u*t*pull+3*u*t*t*(dx-pull)+t*t*t*dx;
      if(at<x)lo=t;else hi=t;
    }
    return a.y+(b.y-a.y)*hi*hi*(3-2*hi);
  }
  return cards.some(c=>{
    if(c.x>=b.x || c.x+c.w<=a.x)return false;
    const y1=yAt(c.x-8),y2=yAt(c.x+c.w+8);
    return Math.max(y1,y2)>c.y-8 && Math.min(y1,y2)<c.y+c.h+8;
  });
}

// Use free gutters around cards. Never carry hand-placed routing points into a fresh arrangement.
function route(a,b,cards,from,to,gap) {
  if (!blocked(a,b,cards)) return [];
  const left=from.right+gap, right=Math.max(12,to.x-gap);
  if (left<=right && !cards.some(c=>c.x<right && c.x+c.w>left)){
    const x=Math.round((left+right)/2);
    return [{x,y:a.y},{x,y:b.y}];
  }
  const spans=cards.filter(c=>c.x<=Math.max(left,right) && c.x+c.w>=Math.min(left,right))
                   .map(c=>[c.y,c.y+c.h]).sort((a,b)=>a[0]-b[0]);
  const lanes=[];
  let end=0;
  for(const [top,bottom] of spans){
    if(top-end>=24)lanes.push(Math.round((top+end)/2));
    end=Math.max(end,bottom);
  }
  if(end+24<=9000)lanes.push(end+24);
  const mid=(a.y+b.y)/2;
  const y=lanes.sort((p,q)=>Math.abs(p-mid)-Math.abs(q-mid))[0];
  return [{x:left,y:a.y},{x:left,y},{x:right,y},{x:right,y:b.y}];
}

export function arrangeGraph(cards,links,options,availableWidth) {
  const [gapX,gapY]={COMPACT:[68,36],NORMAL:[86,52],WIDE:[120,76]}[options.spacing];
  const fits=placed=>placed.every(c=>c.x<=8000 && c.y<=8000 && c.x+c.w<=8960 && c.y+c.h<=8960);
  let placed;
  if(options.layout==='COLUMNS')placed=pack(columns(cards,links,options.limit),false,gapX,gapY);
  if(!placed || !fits(placed)){
    const step=Math.max(...cards.map(c=>c.w))+gapX;
    let count=Math.max(1,Math.min(cards.length,Math.floor((availableWidth-76+gapX)/step)));
    // Equal column tracks leave vertical lanes open across rows with mixed preview sizes.
    const wrap=n=>{
      const rows=[];
      for(let i=0;i<cards.length;i+=n)rows.push(cards.slice(i,i+n));
      return pack(rows,true,gapX,gapY).map((c,i)=>({...c,x:38+i%n*step}));
    };
    count=Math.min(count,Math.floor((8000-38)/step)+1);
    placed=wrap(count);
    while(!fits(placed) && count<cards.length && 38+count*step<=8000)placed=wrap(++count);
    if(!fits(placed))throw Error('The graph is too large to arrange. Reduce card sizes or collapse a group.');
  }
  const rights=new Map();
  for(const c of placed)rights.set(c.x,Math.max(rights.get(c.x)||0,c.x+c.w));
  const byId=new Map(placed.map(c=>[c.id,{...c,right:rights.get(c.x)}]));
  const routes={};
  for(const link of links){
    const from=byId.get(link.from),to=byId.get(link.to);
    const a={x:from.x+from.w,y:from.y+link.outY},b={x:to.x,y:to.y+link.inY};
    const points=route(a,b,placed,from,to,Math.min(32,Math.floor(gapX/2)));
    if(points.length)routes[link.key]=points;
  }
  return {positions:placed.map(c=>[c.id,c.x,c.y]),routes};
}

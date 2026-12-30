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
  if (!lanes.length) return null;
  const mid=(a.y+b.y)/2;
  const y=lanes.sort((p,q)=>Math.abs(p-mid)-Math.abs(q-mid))[0];
  return [{x:left,y:a.y},{x:left,y},{x:right,y},{x:right,y:b.y}];
}

// The grid is anchored to the board, not the current viewport or zoom.
export const gridStep=20;
export function snap(value,minimum=0,maximum=8000) {
  return Math.max(Math.ceil(minimum/gridStep)*gridStep,
    Math.min(Math.floor(maximum/gridStep)*gridStep,Math.round(value/gridStep)*gridStep));
}

function free(a,b,boxes) {
  const x1=Math.min(a.x,b.x),x2=Math.max(a.x,b.x);
  const y1=Math.min(a.y,b.y),y2=Math.max(a.y,b.y);
  return !boxes.some(r=>x1<r.x+r.w && x2>r.x && y1<r.y+r.h && y2>r.y);
}

function usable(points,a,b,cards) {
  if (!points?.length || points.length>20 || points[0].x<=a.x || points.at(-1).x>=b.x) return false;
  const path=[a,...points,b];
  return points.every(p=>p.x>=0 && p.x<=9000 && p.y>=0 && p.y<=9000)
    && path.slice(1).every((p,i)=>free(path[i],p,cards));
}

// Manually positioned cards need not form columns or leave a clear lane across
// the whole board. Search only the horizontal and vertical lines at their margins.
// Each breadth-first level adds one bend. Keep the shortest path at equal depth.
function detour(a,b,cards,pad) {
  const start={x:a.x+pad,y:a.y},end={x:b.x-pad,y:b.y};
  if (end.x<0 || start.x>9000 || !free(a,start,cards) || !free(end,b,cards)) return null;
  const boxes=cards.map(c=>({x:c.x-pad,y:c.y-pad,w:c.w+2*pad,h:c.h+2*pad}));
  const coords=values=>[...new Set(values.filter(x=>x>=0 && x<=9000))].sort((a,b)=>a-b);
  const xs=coords([start.x,end.x,...cards.flatMap(c=>[c.x-pad,c.x+c.w+pad])]);
  const ys=coords([a.y,b.y,...cards.flatMap(c=>[c.y-pad,c.y+c.h+pad])]);
  const key=(x,y)=>y*xs.length+x;
  let front=new Map(), vertical=true;
  const seen=[new Set(),new Set()];
  const i=xs.indexOf(start.x),j=ys.indexOf(start.y);
  if(i<0||j<0||!free(start,start,boxes)||!free(end,end,boxes))return null;
  front.set(key(i,j),{i,j,point:start,cost:0,prev:null});
  for(let depth=1;depth<=20 && front.size;depth++,vertical=!vertical){
    const next=new Map(),done=seen[depth%2];
    let best=null;
    for(const node of front.values()){
      for(const sign of [-1,1]){
        let x=node.i,y=node.j;
        while(true){
          if(vertical)y+=sign;else x+=sign;
          if(x<0||x>=xs.length||y<0||y>=ys.length)break;
          const id=key(x,y);
          const point={x:xs[x],y:ys[y]};
          if(!free(node.point,point,boxes))break;
          if(done.has(id))continue;
          const cost=node.cost+Math.abs(node.point.x-point.x)+Math.abs(node.point.y-point.y);
          if(next.has(id) && next.get(id).cost<=cost)continue;
          const state={i:x,j:y,point,cost,prev:node};
          next.set(id,state);
          if(point.x===end.x && point.y===end.y && (!best||best.cost>cost))best=state;
        }
      }
    }
    if(best){
      const points=[];
      for(let node=best;node;node=node.prev)points.unshift(node.point);
      if(!vertical)points.pop(); // The final horizontal segment continues to the socket.
      if(usable(points,a,b,cards))return points;
    }
    for(const id of next.keys())done.add(id);
    front=next;
  }
  return null;
}

export function routeConnections(cards,links,gap=32) {
  const byId=new Map(cards.map(c=>[c.id,{...c,right:c.x+c.w}]));
  const routes={},unresolved=[];
  for(const link of links){
    const from=byId.get(link.from),to=byId.get(link.to);
    const a={x:from.right,y:from.y+link.outY},b={x:to.x,y:to.y+link.inY};
    if(!blocked(a,b,cards)){
      routes[link.key]=[]; // Explicitly clear any old bends on a direct link.
      continue;
    }
    const candidate=route(a,b,cards,from,to,gap);
    let path=usable(candidate,a,b,cards)?candidate:null;
    for(const pad of [16,8,2]){
      if(path)break;
      path=detour(a,b,cards,pad);
    }
    if(path)routes[link.key]=path;
    else unresolved.push(link.key); // Overlapping endpoints: preserve this link's manual route.
  }
  return {routes,unresolved};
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
  if(options.snap)placed=placed.map(c=>({...c,x:snap(c.x,20),y:snap(c.y)}));
  const {routes,unresolved}=routeConnections(placed,links,Math.min(32,Math.floor(gapX/2)));
  if(unresolved.length)throw Error('Some cards have no free route. Increase spacing or reduce card sizes.');
  for(const key of Object.keys(routes))if(!routes[key].length)delete routes[key];
  return {positions:placed.map(c=>[c.id,c.x,c.y]),routes};
}

import {gridStep} from './arrange.mjs';

export function rectangle(a,b) {
  return {x:Math.min(a.x,b.x),y:Math.min(a.y,b.y),w:Math.abs(a.x-b.x),h:Math.abs(a.y-b.y)};
}

export function inRectangle(rect,cards,keep) {
  const ids=new Set(keep);
  for(const c of cards)if(!c.bypass && c.x<rect.x+rect.w && c.x+c.w>rect.x &&
    c.y<rect.y+rect.h && c.y+c.h>rect.y)ids.add(c.id);
  return ids;
}

// Clamp a single translation so hitting a board edge never squeezes the selection.
export function translation(cards,dx,dy,grid,anchor=cards[0]) {
  function limit(axis,offset,margin) {
    const coords=cards.map(c=>c[axis]);
    const min=Math.min(...coords);
    let lo=Math.min(0,margin-min),hi=8000-Math.max(...coords);
    if(grid){
      const origin=anchor[axis];
      const first=Math.ceil((origin+lo)/gridStep)*gridStep;
      const last=Math.floor((origin+hi)/gridStep)*gridStep;
      if(first>last)return 0;
      const target=Math.round((origin+offset)/gridStep)*gridStep;
      return Math.max(first,Math.min(last,target))-origin;
    }
    return Math.max(lo,Math.min(hi,offset));
  }
  return {x:limit('x',dx,12),y:limit('y',dy,0)};
}

export function shiftPoints(points,delta) {
  return points.map(p=>({x:Math.max(0,Math.min(9000,p.x+delta.x)),
    y:Math.max(0,Math.min(9000,p.y+delta.y))}));
}

// Prefer the nearest open region to the right or below the selected cards.
// Try other free lanes before falling back to an offset on a very full board.
export function pastePosition(box,cards,grid,point) {
  const normalize=(v,limit)=>Math.max(0,Math.min(grid?Math.floor(limit/gridStep)*gridStep:limit,
    grid?Math.round(v/gridStep)*gridStep:v));
  const maxX=8000-box.spanX,maxY=8000-box.spanY;
  const place=(x,y)=>({x:normalize(x,maxX),y:normalize(y,maxY)});
  const origin=point||box;
  if(point)return place(point.x,point.y);
  const xs=[box.x,40,...cards.map(c=>c.x+c.w+60)];
  const ys=[box.y,40,...cards.map(c=>c.y+c.h+60)];
  let best,score=Infinity;
  for(const x of xs)for(const y of ys){
    const p=place(x,y);
    const distance=Math.hypot(p.x-origin.x,p.y-origin.y);
    if(distance>=score || cards.some(c=>p.x+box.w+16>c.x && p.x<c.x+c.w+16 &&
      p.y+box.h+16>c.y && p.y<c.y+c.h+16))continue;
    best=p;score=distance;
  }
  return best||place(box.x+40,box.y+40);
}

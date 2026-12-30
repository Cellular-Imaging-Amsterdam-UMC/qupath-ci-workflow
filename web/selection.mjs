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

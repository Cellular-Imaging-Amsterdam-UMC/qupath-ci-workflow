import test from 'node:test';
import assert from 'node:assert/strict';
import {arrangeGraph, sizeFor} from './arrange.mjs';

const cards=['image','check','clean','blue','red','measure','plot','save'].map((id,i)=>({
  id,w:[219,219,320,350,460,219,360,219][i],h:i===4?570:200
}));
const links=[[0,1],[1,2],[2,3],[2,4],[3,5],[4,5],[5,6],[6,7],[0,7]].map(([a,b])=>({
  key:a+'-'+b,from:cards[a].id,to:cards[b].id,outY:64,inY:81
}));
test('sizing keeps enabled previews, enlarges small ones and removes unused space',()=>{
  assert.deepEqual(sizeFor({preview:false,width:300,extra:50}),{width:219,extra:0,preview:false});
  assert.deepEqual(sizeFor({preview:true,width:240,extra:0}),{width:320,extra:72,preview:true});
  assert.deepEqual(sizeFor({preview:true,width:432,extra:200}),{width:432,extra:200,preview:true});
});
test('stack parallel branches, maintain processing order and drop obsolete points',()=>{
  const opts={layout:'COLUMNS',limit:3,spacing:'NORMAL'};
  const a=arrangeGraph(cards,links,opts,1300);
  assert.equal(a.positions[3][1],a.positions[4][1]);
  assert.ok(a.positions[3][2]<a.positions[4][2]);
  assert.ok(a.routes['0-7'].length);
  assert.deepEqual(a,arrangeGraph(cards,links.map(l=>({...l,points:[{x:7654,y:123}]})),opts,1300));
  const b=arrangeGraph(cards,links,{...opts,layout:'ROWS'},5000);
  assert.ok(!b.routes['0-1']);
  assert.ok(b.routes['0-7']);
});
test('card interiors are clear and saved routes fit the canvas at each spacing',()=>{
  for (const layout of ['COLUMNS','ROWS']) for(const spacing of ['NORMAL','COMPACT','WIDE'])
  for (const limit of [1,2,3,6]) for (const width of [400,960,2500]) {
    const {positions,routes}=arrangeGraph(cards,links,{layout,spacing,limit},width);
    const boxes=new Map(positions.map(([id,x,y])=>[id,{...cards.find(c=>c.id===id),x,y}]));
    for(const a of boxes.values())for(const b of boxes.values())if(a!==b)
      assert.ok(a.x+a.w<b.x||b.x+b.w<a.x||a.y+a.h<b.y||b.y+b.h<a.y);
    for(const link of links){
      const a=boxes.get(link.from),b=boxes.get(link.to);
      const points=routes[link.key]||[];
      assert.ok(points.length<=20 && points.every(p=>p.x>=0&&p.x<=9000&&p.y>=0&&p.y<=9000));
      const first={x:a.x+a.w,y:a.y+link.outY},last={x:b.x,y:b.y+link.inY};
      const route=[first,...points,last];
      for(let j=1;j<route.length;j++){
        const s=route[j-1],e=route[j],pull=Math.max(38,(e.x-s.x)/2);
        for(let i=1;i<100;i++){
          const t=i/100,u=1-t;
          const x=points.length?s.x*u+t*e.x:s.x*u**3+3*(s.x+pull)*u*u*t+3*(e.x-pull)*u*t*t+e.x*t**3;
          const y=points.length?s.y*u+t*e.y:s.y+(e.y-s.y)*t*t*(3-2*t);
          for(const c of boxes.values())assert.ok(x<=c.x+1e-6||x>=c.x+c.w-1e-6||y<=c.y+1e-6||y>=c.y+c.h-1e-6,
              [layout,spacing,limit,width,link.key,c.id,x,y].join(' '));
        }
      }
    }
  }
});

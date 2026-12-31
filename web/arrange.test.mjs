import test from 'node:test';
import assert from 'node:assert/strict';
import {arrangeGraph, sizeFor, routeConnections, snap, resizeBox, clearRoute, routeVia} from './arrange.mjs';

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

test('snap is in board units and does not change size, preview or the input model',()=>{
  assert.equal(snap(38),40);
  assert.equal(snap(1995.2636),2000);
  assert.equal(snap(2,12),20);
  assert.equal(snap(8009),8000);
  for(const layout of ['COLUMNS','ROWS']) {
    const {positions}=arrangeGraph(cards,links,{layout,limit:3,spacing:'NORMAL',snap:true},1400);
    for(const [,x,y] of positions)assert.ok(x%20===0 && y%20===0);
    const out=arrangeGraph(cards,links,{layout,limit:3,spacing:'NORMAL',snap:true},1400);
    assert.ok(Object.values(out.routes).flat().length);
    const placed=positions.map(([id,x,y])=>({...cards.find(c=>c.id===id),x,y}));
    const auto=routeConnections(placed,links);
    assert.deepEqual(out.routes,Object.fromEntries(Object.entries(auto.routes).filter(([,v])=>v.length)));
    assert.ok(Object.values(out.routes).flat().some(p=>p.x%20!==0 || p.y%20!==0));
  }
});

test('routing alone clears stale bends, keeps fractional card positions and avoids staggered obstacles',()=>{
  const placed=[
    {id:'a',x:38.2,y:101.75,w:250,h:210},
    {id:'b',x:381,y:20,w:230,h:340},
    {id:'c',x:478,y:395,w:280,h:340},
    {id:'d',x:814.2,y:119.7,w:220,h:320},
    {id:'e',x:720,y:510,w:315,h:200}
  ];
  const before=JSON.stringify(placed);
  const items=[['a','b'],['a','d'],['d','a'],['b','c']].map(([from,to])=>({
    from,to,outY:50,inY:60,key:from+to,points:[{x:7000,y:7100}]}));
  const {routes,unresolved}=routeConnections(placed,items);
  assert.deepEqual(unresolved,[]);
  assert.deepEqual(routes.ab,[]);
  assert.equal(JSON.stringify(placed),before);
  for(const link of items.slice(1)){
    const a=placed.find(c=>c.id===link.from), b=placed.find(c=>c.id===link.to);
    const points=routes[link.key];
    assert.ok(points.length && points.length<=20);
    const path=[{x:a.x+a.w,y:a.y+link.outY}, ...points, {x:b.x,y:b.y+link.inY}];
    for(let i=1;i<path.length;i++){
      const p=path[i-1],q=path[i];
      assert.ok(p.x===q.x||p.y===q.y);
      for(const c of placed)assert.ok(Math.max(p.x,q.x)<=c.x || Math.min(p.x,q.x)>=c.x+c.w ||
          Math.max(p.y,q.y)<=c.y || Math.min(p.y,q.y)>=c.y+c.h);
    }
  }
});

test('detour threads a narrow gap and flags covered ports rather than moving a card',()=>{
  const input={id:'a',x:35,y:200,w:215,h:215}, output={id:'b',x:950,y:120,w:215,h:215};
  const link={key:'wire',from:'a',to:'b',outY:70,inY:70};
  const walls=[{id:'one',x:300,y:0,w:240,h:360},{id:'two',x:580,y:100,w:320,h:580},
    {id:'three',x:240,y:455,w:320,h:310}];
  const result=routeConnections([input,output,...walls],[link]);
  assert.deepEqual(result.unresolved,[]);
  assert.ok(result.routes.wire.length>4);
  const blocked=routeConnections([input,output,{id:'overlap',x:225,y:230,w:100,h:100}],[link]);
  assert.deepEqual(blocked.unresolved,['wire']);
  assert.ok(!('wire' in blocked.routes));
});

test('dragged edges snap to the board, preserving the far edge and accounting for wrapping',()=>{
  const card={x:100,y:120,width:319,extra:50,height:213};
  const base=w=>w<300?193:163;
  for(const dir of ['n','ne','e','se','s','sw','w','nw']){
    for(const delta of [-38,37]){
      const b=resizeBox(card,dir,delta,delta,true,base);
      if(dir.includes('n')){assert.equal(b.top%20,0);assert.equal(b.top+b.height,333);}
      if(dir.includes('s')){assert.equal((b.top+b.height)%20,0);assert.equal(b.top,120);}
      if(dir.includes('e')){assert.equal((b.left+b.width)%20,0);assert.equal(b.left,100);}
      if(dir.includes('w')){assert.equal(b.left%20,0);assert.equal(b.left+b.width,419);}
      assert.equal(b.height,base(b.width)+b.extra);
      assert.ok(b.width>=219 && b.width<=1200 && b.extra>=0 && b.extra<=900);
    }
  }
  assert.deepEqual(resizeBox(card,'se',5,-9,false,base),{left:100,top:120,width:324,height:204,extra:41});
  const min=resizeBox(card,'se',-5000,-5000,true,base);
  assert.equal(min.width,220);
  assert.equal(min.height,200);
  const max=resizeBox(card,'se',5000,5000,true,base);
  assert.equal(max.width,1200);
  assert.equal(max.height,1060);
});

test('a taller preview blocks an old bend and a direct curve cannot enter an intervening card',()=>{
  const source={id:'a',x:20,y:60,w:220,h:200},dest={id:'b',x:820,y:60,w:220,h:200};
  const preview={id:'plot',x:340,y:20,w:390,h:200};
  const cards=[source,preview,dest];
  const link={key:'a/b/DATA',from:'a',to:'b',outY:55,inY:55};
  const check=points=>clearRoute({x:240,y:115},{x:820,y:115},points,cards,'a','b');
  assert.equal(check([]),false);
  const old=[{x:276,y:115},{x:276,y:250},{x:766,y:250},{x:766,y:115}];
  assert.ok(check(old));
  preview.h=390;
  assert.equal(check(old),false);
  const {routes,unresolved}=routeConnections(cards,[link]);
  assert.deepEqual(unresolved,[]);
  assert.ok(check(routes[link.key]));
  assert.equal(clearRoute({x:240,y:115},{x:820,y:165},[],cards,'a','b'),false);
});

import {rectangle, inRectangle, translation, shiftPoints} from './selection.mjs';

test('selection works in both directions and keeps an additive selection',()=>{
  const cards=[{id:'one',x:10,y:15,w:34,h:33},{id:'two',x:20,y:80,w:32,h:63},
    {id:'off',x:6,y:36,w:44,h:54,bypass:true},{id:'three',x:80,y:99,w:40,h:56}];
  const a={x:22,y:29},b={x:72,y:105};
  assert.deepEqual(rectangle(a,b),rectangle(b,a));
  assert.deepEqual([...inRectangle(rectangle(a,b),cards,[])],['one','two']);
  assert.deepEqual([...inRectangle(rectangle(b,a),cards,['three'])],['three','one','two']);
});

test('one grid delta moves all cards and interior bends together, including at the boundary',()=>{
  const cards=[{x:20,y:60},{x:7990,y:500}];
  const legacy=[{x:27,y:51},{x:362,y:137}];
  assert.deepEqual(translation(legacy,9,10,true,legacy[1]),{x:18,y:3});
  const snapped=translation(cards,-500,11,true);
  assert.ok(snapped.x===0 && snapped.y===20);
  const delta=translation(cards,10000,-500,false);
  assert.deepEqual(delta,{x:10,y:-60});
  assert.deepEqual(shiftPoints([{x:123,y:345}],delta),[{x:133,y:285}]);
});

test('dragging a bend keeps the exact requested position, including around a blocking card',()=>{
  const nodes=[{id:'top',x:40,y:20,w:219,h:125},{id:'bottom',x:40,y:220,w:219,h:132},
    {id:'next',x:300,y:20,w:320,h:352}];
  const a={x:259,y:75}, b={x:40,y:275};
  const anchors=[{x:276,y:75},{x:275,y:184},{x:24,y:184},{x:24,y:275}];
  for(const [i,p] of [[1,{x:288.25,y:178.25}],[1,{x:99,y:178}],[0,{x:130,y:10}],[3,{x:258,y:385}]]){
    const changed=anchors.map((v,j)=>j===i?p:v);
    const path=routeVia(a,b,changed,nodes,'top','bottom');
    assert.ok(path && clearRoute(a,b,path,nodes,'top','bottom'));
    assert.deepEqual(path.filter(v=>changed.includes(v)),changed);
  }
  assert.equal(routeVia(a,b,[{x:214,y:54}],nodes,'top','bottom'),null);
  assert.equal(routeVia(a,b,Array(21).fill({x:280,y:186}),nodes,'top','bottom'),null);
});

test('automatic bends preserve exact socket heights and off-grid card positions',()=>{
  const cards=[{id:'one',x:38.2,y:21.5,w:219,h:125},{id:'two',x:38.2,y:205.1,w:219,h:125}];
  const links=[{from:'one',to:'two',key:'wire',outY:55,inY:55}];
  const result=routeConnections(cards,links);
  assert.deepEqual(result.unresolved,[]);
  assert.ok(result.routes.wire.length>0);
  assert.equal(result.routes.wire[0].y,76.5);
  assert.equal(result.routes.wire.at(-1).y,260.1);
  assert.equal(result.routes.wire[0].x,result.routes.wire[1].x);
  assert.equal(result.routes.wire.at(-1).x,result.routes.wire.at(-2).x);
  assert.equal(cards[0].x,38.2);
  assert.ok(routeVia({x:257.2,y:76.5},{x:38.2,y:260.1},result.routes.wire,cards,'one','two'));
});

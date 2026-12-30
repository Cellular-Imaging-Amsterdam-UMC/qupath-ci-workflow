import test from 'node:test';
import assert from 'node:assert/strict';
import {visibleLinks,visiblePorts,dataLines,accepts} from './data-ports.mjs';

test('multiple saved routes become one wire without modifying the v1 graph',()=>{
  const links=[{source:'x',target:'y',port:'OBJECTS'},{source:'x',target:'y',port:'MEASUREMENTS'},
    {source:'x',target:'y',port:'RESULTS'},{source:'y',target:'z'}];
  const routes={'x/y/MEASUREMENTS':[{x:1,y:2}],'x/y/RESULTS':[{x:10,y:15}]};
  const before=JSON.stringify({links,routes});
  const display=visibleLinks(links,routes);
  assert.equal(display.length,3);
  assert.deepEqual(display[0].channels,['OBJECTS','MEASUREMENTS']);
  assert.deepEqual(display[1].channels,['RESULTS']);
  assert.deepEqual(display[2].channels,['IMAGES']);
  assert.deepEqual(display[0].points,routes['x/y/MEASUREMENTS']);
  display[0].points[0].x=0;
  assert.equal(JSON.stringify({links,routes}),before);
});
test('results remain separate and incompatible data routes are not highlighted',()=>{
  assert.deepEqual(visiblePorts(['IMAGES','OBJECTS','MEASUREMENTS','RESULTS']),['DATA','RESULTS']);
  const source={id:'a',kind:'SEGMENTATION',outputKinds:['OBJECTS','MEASUREMENTS']};
  assert.ok(accepts(source,{id:'b',kind:'TRACKASTRA',inputKinds:['OBJECTS']},'DATA'));
  assert.ok(!accepts(source,{id:'c',kind:'DENOISE',inputKinds:['IMAGES']},'DATA'));
  assert.ok(!accepts(source,{id:'c',kind:'SAVE_RESULTS',inputKinds:['RESULTS']},'DATA'));
  assert.ok(!accepts({id:'c',kind:'INTERACTIVE_ANALYSIS',outputKinds:['RESULTS']},{id:'d',kind:'OMERO_RESULTS',inputKinds:['RESULTS']},'RESULTS'));
});
test('real entry counts remain distinct from step-specific object counts and old archives',()=>{
  const outputs=['OBJECTS','MEASUREMENTS'];
  assert.deepEqual(dataLines(outputs,{images:1,annotations:2,detections:395,objects:2,measurementColumns:74},'DATA'),
    [['IMAGES','1 image'],['OBJECTS','2 annotations'],['OBJECTS','395 detections'],['MEASUREMENTS','74 measurement columns']]);
  assert.deepEqual(dataLines(outputs,{images:1,objects:10,columns:5},'DATA').map(s=>s[1]),['1 image','10 objects','5 measurement columns']);
  assert.deepEqual(dataLines(['IMAGES','OBJECTS'],{images:32,objectImages:13},'DATA',['OBJECTS'])[0],['IMAGES','13 images']);
  assert.deepEqual(dataLines(['RESULTS'],{results:0},'RESULTS'),[['RESULTS','0 result files']]);
  assert.deepEqual(dataLines(['IMAGES'],null,'DATA'),[['IMAGES','Image']]);
});

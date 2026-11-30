import {build} from 'esbuild';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
const bundle = await build({entryPoints:['graph.js'],bundle:true,format:'iife',target:'safari15',write:false,legalComments:'inline'});
const css = await readFile('graph.css','utf8');
const js = bundle.outputFiles[0].text.replace(/<\/script/gi, '<\\/script');
let page = await readFile('index.html','utf8');
page = page.replace('__STYLE__',()=>css).replace('__SCRIPT__',()=>js);
await mkdir('dist',{recursive:true});
await writeFile('dist/index.html',page);

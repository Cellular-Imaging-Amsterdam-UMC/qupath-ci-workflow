// DATA is a view over the v1 ports. Do not write it into a workflow or into MCP responses.
export const visualType = port => port === 'RESULTS' ? 'RESULTS' : 'DATA';
export const visiblePorts = ports => [...new Set(ports.map(visualType))];

export function visibleLinks(links, routes={}) {
  const unique=new Map();
  for(const link of links){
    const type=link.port||'IMAGES',kind=visualType(type);
    const stem=link.source+'/'+link.target+'/';
    const key=stem+kind;
    if(!unique.has(key))unique.set(key,{source:link.source,target:link.target,kind,key,channels:[],points:[]});
    const edge=unique.get(key);
    edge.channels.push(type);
    if(!edge.points.length && routes[stem+type]?.length)edge.points=routes[stem+type].map(p=>({...p}));
  }
  return [...unique.values()];
}

export function accepts(source,target,kind) {
  return source.id!==target.id && source.outputKinds.some(type=>visualType(type)===kind &&
    target.inputKinds.includes(type) && (target.kind!=='OMERO_RESULTS'||source.kind==='ANALYSIS'));
}

export function dataTypes(outputs,stats) {
  const types=[];
  if(outputs.some(p=>p!=='RESULTS')){
    types.push('IMAGES');
    if(outputs.includes('OBJECTS') || stats?.annotations>0 || stats?.detections>0)types.push('OBJECTS');
    if(outputs.includes('MEASUREMENTS') || stats?.measurementColumns>0)types.push('MEASUREMENTS');
  }
  return types;
}

function quantity(n, one, many=one+'s'){
  return n.toLocaleString('en-US')+' '+(n===1?one:many);
}

// Absent counts are unknown. Never report them as zero, especially on older archives.
export function dataLines(outputs,stats,kind,channels=[]) {
  if(kind==='RESULTS')return [['RESULTS',stats?.results==null?'Analysis results':quantity(stats.results,'result file')]];
  const types=dataTypes(outputs,stats);
  const rows=[];
  const imageCount=channels.length===1 && channels[0]==='OBJECTS' ? stats?.objectImages??stats?.images : stats?.images;
  if(types.includes('IMAGES'))rows.push(['IMAGES',imageCount==null?'Image':quantity(imageCount,'image')]);
  if(types.includes('OBJECTS')){
    if(stats?.annotations!=null && stats?.detections!=null){
      rows.push(['OBJECTS',quantity(stats.annotations,'annotation')]);
      rows.push(['OBJECTS',quantity(stats.detections,'detection')]);
    } else rows.push(['OBJECTS',stats?.objects==null?'Annotations & detections':quantity(stats.objects,'object')]);
  }
  if(types.includes('MEASUREMENTS')){
    const n=stats?.measurementColumns??stats?.columns;
    rows.push(['MEASUREMENTS',n==null?'Measurements':quantity(n,'measurement column')]);
  }
  return rows;
}

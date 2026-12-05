// Synthetic stand-in for our own API; never configure real credentials here.
const http=require('http');
const tickets=new Map();let scenario='success';let dropped=false;
http.createServer((req,res)=>{
 let chunks=[];req.on('data',c=>chunks.push(c));req.on('end',()=>{
  let body;try{body=JSON.parse(Buffer.concat(chunks).toString());}catch{return reply(400,{});}
  /** Scrive la risposta JSON simulata con lo stato HTTP scelto per lo scenario. */
  function reply(code,obj){res.writeHead(code,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(obj));}
  if(req.method!=='POST')return reply(501,{});
  const path=req.url.replace(/^\/api/,'');
  if(path==='/v1/enrollment/scenario'){scenario=body.scenario;dropped=false;tickets.clear();return reply(200,{});}
  if(scenario==='redirect'){res.writeHead(302,{Location:'http://127.0.0.1:1/never'});return res.end();}
  if(scenario==='oversize')return reply(200,{padding:'x'.repeat(20000)});
  if(scenario==='refused')return reply(403,{error:'expired'});
  if(path==='/v1/enrollment/start'){
   let t=tickets.get(body.request_id);
   if(!t){t={secret:body.request_secret,device:body.device_id};tickets.set(body.request_id,t);}
   if(t.secret!==body.request_secret)return reply(403,{});
   return reply(200,{code:'01234567',expires_at:new Date(Date.now()+900000).toISOString()});
  }
  const t=tickets.get(body.request_id);if(!t||t.secret!==body.request_secret)return reply(403,{});
  if(path==='/v1/enrollment/status')return reply(200,t.completed?{status:'completed'}:{status:'approved',config:{
   device_id:t.device,url:'wss://fixture.invalid/mqtt',username:'phone-'+'a'.repeat(32),password:'p'.repeat(48),
   access_url:'https://fixture.invalid/api/v1/device-access',access_token:'t'.repeat(64),credential_id:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'}});
  if(path==='/v1/enrollment/complete'){
   if(body.access_token!=='t'.repeat(64))return reply(403,{});
   t.completed=true;
   if(scenario==='lost-complete'&&!dropped){dropped=true;return reply(503,{error:'synthetic response loss after commit'});}
   return reply(200,{status:'completed'});
  }
  return reply(501,{});
 });
}).listen(process.env.PORT||4502);

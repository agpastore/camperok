// Telegram contract subset; synthetic chat IDs select provider outcomes.
const http = require('http');
http.createServer((req, res) => {
  /** Scrive la risposta JSON simulata con lo stato HTTP scelto per lo scenario. */
  const reply = (status, body, type='application/json') => {
    res.writeHead(status, {'Content-Type':type});
    res.end(type==='application/json' ? JSON.stringify(body) : body);
  };
  if (req.method !== 'POST' || req.url !== '/botTEST_ONLY/sendMessage') return reply(501, {error:'Not modeled'});
  const body = req.body;
  if (!body || typeof body.text !== 'string' || !body.text.length || body.text.length > 4096 || typeof body.chat_id !== 'string') return reply(400, {ok:false,error_code:400});
  switch (body.chat_id) {
    case '429': return reply(429,{ok:false,error_code:429,parameters:{retry_after:120}});
    case '403': return reply(403,{ok:false,error_code:403,description:'Forbidden'});
    case '500': return reply(500,'<html>Upstream unavailable</html>','text/html');
    case '302': res.writeHead(302,{'Location':'http://127.0.0.1:1/secret-leak'}); return res.end();
    case '2000': return reply(200,'invalid JSON','text/plain');
    case '408': return setTimeout(()=>reply(200,{ok:true,result:{message_id:1}}),1500);
    default: return reply(200,{ok:true,result:{message_id:1,date:1792846800,chat:{id:Number(body.chat_id),type:'private'},text:body.text}});
  }
}).listen(process.env.PORT || 4500);

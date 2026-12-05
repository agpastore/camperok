// Contract: Google Geocoding v3 reverse, synthetic coordinates only.
const http=require('http');
http.createServer((req,res)=>{
 const url=new URL(req.url,'http://localhost');
 /** Invia la risposta HTTP prevista dalla fixture del provider. */
 const send=(body,status=200,type='application/json')=>{res.writeHead(status,{'Content-Type':type});res.end(type==='application/json'?JSON.stringify(body):body);};
 if(req.method!=='GET'||url.pathname!=='/maps/api/geocode/json')return send({error:'Not modeled'},501);
 if(url.searchParams.get('key')!=='TEST_ONLY'||url.searchParams.get('language')!=='it')return send({status:'REQUEST_DENIED',results:[]});
 const lat=Number(url.searchParams.get('latlng').split(',')[0]);
 if(lat===1)return send({status:'ZERO_RESULTS',results:[]});
 if(lat===2)return send({status:'OVER_QUERY_LIMIT',results:[]});
 if(lat===3)return send('<html>unavailable</html>',500,'text/html');
 if(lat===4){res.writeHead(302,{Location:'http://127.0.0.1:1/should-not-follow'});return res.end();}
 if(lat===5)return send('invalid',200,'text/plain');
 if(lat===6)return setTimeout(()=>send({status:'OK',results:[{formatted_address:'Late'}]}),4500);
 return send({status:'OK',results:[{formatted_address:'Indirizzo sintetico di prova',place_id:'TEST_ONLY',geometry:{location:{lat:0,lng:0}}}]});
}).listen(process.env.PORT||4501);

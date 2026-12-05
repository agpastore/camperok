// RFC 8030/8291/8292 transport subset; synthetic path selects the response.
// Never use real subscription endpoints or keys here.
const http = require('http');
http.createServer((req, res) => {
  const match = /^\/send\/(201|404|410|429|503|302|403|408)$/.exec(req.url);
  if (req.method !== 'POST' || !match) { res.writeHead(501); return res.end(); }
  if (req.headers['content-encoding'] !== 'aes128gcm' || !/^vapid /.test(req.headers.authorization || '') || req.headers.ttl !== '300') {
    res.writeHead(400); return res.end();
  }
  const code = Number(match[1]);
  if (code === 408) return setTimeout(() => {res.writeHead(201); res.end();}, 1500);
  const headers = code === 429 ? {'Retry-After': '120'} : code === 302 ? {'Location': 'http://127.0.0.1:1/never-follow'} : {};
  res.writeHead(code, headers); res.end();
}).listen(process.env.PORT || 4501);

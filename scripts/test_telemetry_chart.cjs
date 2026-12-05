const {test}=require('node:test');const assert=require('node:assert/strict');
const C=require('../server/fleet/static/fleet/telemetry-chart.js');
/** Coordina questo passaggio nel flusso per misure energetiche usando i dati forniti dal chiamante. */
const b=(segment,avg)=>({segment,first_at:'2026-10-31T10:00:00Z',last_at:'2026-10-31T10:00:30Z',values:{v:{avg}}});
/** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
test('zero remains a measured point; null splits a line',()=>{const r=C.runs([b(1,0),b(1,null),b(1,1)],'v');assert.equal(r.length,2);assert.equal(r[0][0].y,0);});
/** Verifica il ripristino dello stato dopo riavvio o ricreazione e la distinzione fra zero, valore mancante e dato non disponibile. */
test('different segments never join across missing samples or restarts',()=>{assert.equal(C.runs([b(1,12),b(2,13)],'v').length,2);});
/** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
test('all missing is empty rather than zero; constant zero has finite range',()=>{assert.equal(C.range([b(1,null)],['v']),null);assert.deepEqual(C.range([b(1,0)],['v']),[-.1,.1]);});
/** Verifica la gestione di scadenze, durata e freschezza dei dati. */
test('freshness ages independently and detects future clock',()=>{assert.equal(C.freshness(90,90),'fresh');assert.equal(C.freshness(91,90),'stale');assert.equal(C.freshness(-6,90),'future');});
/** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
test('bucket timestamp is actual observation midpoint',()=>{assert.equal(C.midpoint(b(1,0)),Date.parse('2026-10-31T10:00:15Z'));});

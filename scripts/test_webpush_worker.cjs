/* Exercise the shipped worker, including navigation failures, without real notifications. */
const vm = require('node:vm');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const source = fs.readFileSync(require('node:path').join(__dirname,'../server/fleet/static/fleet/service-worker.js'),'utf8');
const origin='https://camperok.example';
const path='/devices/11111111-1111-1111-1111-111111111111/events/22222222-2222-2222-2222-222222222222/';
/** Predispone fixture e stato iniziale isolati per ciascuna prova. */
function setup(windows=[], opened=null) {
  const handlers={}, calls=[], shown=[];
  const self={location:{origin},/* Registra nella fixture il callback che lo script aggiunge all’elemento simulato. */ addEventListener:(name,handler)=>handlers[name]=handler,
    clients:{/* Restituisce le finestre controllate dalla fixture del service worker. */ matchAll:async()=>windows,/* Simula l’apertura di una finestra e registra la destinazione richiesta. */ openWindow:async url=>{calls.push(url);return opened;}},
    registration:{/* Registra il payload che il worker avrebbe mostrato come notifica. */ showNotification:async(title,options)=>shown.push({title,options})}};
  vm.runInNewContext(source,{self,URL});
  /** Esegue il ciclo di lavoro finché il chiamante lo mantiene attivo per sottoscrizioni e invii Web Push. */
  const run=async(type,event)=>{let task;handlers[type]({...event,/* Memorizza la promessa che deve concludersi prima di terminare l’evento simulato. */ waitUntil:p=>task=p});await task;};
  return {run,calls,shown};
}
(async()=>{
 let test=setup();await test.run('push',{data:{/* Fornisce la risposta JSON fittizia usata dal caso di test. */ json:()=>({title:'Test',body:'Body',url:path})}});
 assert.equal(test.shown[0].options.navigate,origin+path);
 assert.equal(test.shown[0].options.data.url,origin+path);
 test=setup();await test.run('push',{data:{/* Fornisce la risposta JSON fittizia usata dal caso di test. */ json:()=>({web_push:8030,mutable:false,notification:{title:'Declarative',body:'Nested',navigate:origin+path,tag:'nested'}})}});
 assert.equal(test.shown.length,1);assert.equal(test.shown[0].title,'Declarative');
 assert.equal(test.shown[0].options.body,'Nested');assert.equal(test.shown[0].options.navigate,origin+path);
 test=setup();await test.run('push',{data:{/* Fornisce la risposta JSON fittizia usata dal caso di test. */ json:()=>({web_push:8030,notification:{title:'Unsafe',navigate:'https://evil.example'+path}})}});
 assert.equal(test.shown[0].options.navigate,origin+'/');
 for(const url of ['https://evil.example'+path,'javascript:alert(1)','//evil.example'+path,'/accounts/logout/',null]){
  test=setup();await test.run('push',{data:{/* Fornisce la risposta JSON fittizia usata dal caso di test. */ json:()=>({url})}});assert.equal(test.shown[0].options.navigate,origin+'/');
 }
 const event={notification:{/* Registra la chiamata alla chiusura della notifica da parte del worker. */ close(){},data:{url:path}}};
 const calls=[];
 const client={url:origin+'/notifications/',visibilityState:'visible',/* Simula il tentativo del worker di portare una finestra in primo piano. */ focus:async()=>calls.push('focus'),/* Simula la navigazione della finestra e restituisce l’esito previsto dal caso. */ navigate:async url=>{calls.push(url);return client;}};
 test=setup([client]);await test.run('notificationclick',event);
 assert.deepEqual(calls,['focus',origin+path,'focus']);assert.equal(test.calls.length,0);
 // Original implementation rejected here without opening a fallback window.
 test=setup([{...client,/* Simula la navigazione della finestra e restituisce l’esito previsto dal caso. */ navigate:async()=>{throw new Error('navigate failed');}}]);await test.run('notificationclick',event);assert.deepEqual(test.calls,[origin+path]);
 test=setup([{...client,/* Simula la navigazione della finestra e restituisce l’esito previsto dal caso. */ navigate:async()=>null}]);await test.run('notificationclick',event);assert.deepEqual(test.calls,[origin+path]);
 test=setup([{...client,/* Simula il tentativo del worker di portare una finestra in primo piano. */ focus:async()=>{throw new Error('focus failed');}}]);await test.run('notificationclick',event);assert.equal(test.calls.length,0);
 test=setup();await test.run('notificationclick',event);assert.deepEqual(test.calls,[origin+path]);
 let resumed=false;
 test=setup([],{url:origin+'/',/* Simula la navigazione della finestra e restituisce l’esito previsto dal caso. */ navigate:async url=>{assert.equal(url,origin+path);resumed=true;},/* Simula il tentativo del worker di portare una finestra in primo piano. */ focus:async()=>{}});await test.run('notificationclick',event);assert.equal(resumed,true);
 console.log('Web Push worker: native URL, unsafe URL rejection, existing window, failed/null navigation, failed focus, closed PWA and resumed start page passed.');
})().catch(error=>{console.error(error);process.exitCode=1;});

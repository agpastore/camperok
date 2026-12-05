/* Node-only behavior checks: no browser, network, or account state. */
const {test}=require('node:test');const assert=require('node:assert/strict');
const vm=require('node:vm'),fs=require('node:fs');
const code=fs.readFileSync(require('node:path').join(__dirname,'../server/fleet/static/fleet/theme.js'),'utf8');
/** Predispone fixture e stato iniziale isolati per ciascuna prova. */
function setup(saved, dark=false, blocked=false){
 const listeners={},change={},storage={};let value=saved;
 const select={value:'',/* Registra nella fixture il callback che lo script aggiunge all’elemento simulato. */ addEventListener:(key,fn)=>change[key]=fn};
 const media={matches:dark,/* Registra nella fixture il callback che lo script aggiunge all’elemento simulato. */ addEventListener:(key,fn)=>listeners.media=fn};
 const html={dataset:{},style:{}};
 const document={
   documentElement:html,
   // Lo script aggiorna le copie del selettore nelle navigazioni desktop e mobile.
   querySelectorAll:selector=>selector==='.theme-choice'?[select]:[],
   querySelector:()=>null,
   addEventListener:(key,fn)=>listeners[key]=fn,
 };
 const window={/* Simula la preferenza di colore del sistema e i relativi cambiamenti. */ matchMedia:()=>media,/* Registra nella fixture il callback che lo script aggiunge all’elemento simulato. */ addEventListener:(key,fn)=>storage[key]=fn};
 vm.runInNewContext(code,{document,window,localStorage:{/* Simula la lettura delle preferenze del browser in memoria. */ getItem:()=>{if(blocked)throw Error();return value;},/* Conserva nella fixture il valore di tema richiesto dallo script. */ setItem:(k,v)=>{if(blocked)throw Error();value=v;}}});
 listeners.DOMContentLoaded();return {html,select,media,listeners,change,storage,/* Coordina questo passaggio nel flusso usando i dati forniti dal chiamante. */ value:()=>value};
}
/** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
test('follows system until an explicit preference is chosen',()=>{const s=setup(null,true);assert.equal(s.html.dataset.theme,'dark');s.media.matches=false;s.listeners.media();assert.equal(s.html.dataset.theme,'light');s.change.change({target:{value:'dark'}});s.listeners.media();assert.equal(s.html.dataset.theme,'dark');assert.equal(s.value(),'dark');});
/** Verifica la conservazione dei dati e dello stato già registrati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
test('saved preference survives reload and invalid values use system',()=>{assert.equal(setup('light',true).html.dataset.theme,'light');assert.equal(setup('invalid',true).html.dataset.theme,'dark');});
/** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
test('blocked storage does not break theme selection',()=>{const s=setup(null,false,true);s.change.change({target:{value:'dark'}});assert.equal(s.html.dataset.theme,'dark');});
/** Verifica il comportamento quando l’operazione viene interrotta o disabilitata. */
test('synchronizes other tabs and returns to system after storage clear',()=>{const s=setup('light',true);s.storage.storage({key:'camperok.theme',newValue:'dark'});assert.equal(s.select.value,'dark');s.storage.storage({key:null,newValue:null});assert.equal(s.select.value,'system');assert.equal(s.html.dataset.theme,'dark');});

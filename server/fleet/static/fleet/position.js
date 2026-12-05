(() => {
  'use strict';
  const app=document.getElementById('position-app'); if(!app)return;
  /** Seleziona il nodo della pagina a partire dal suo identificativo. */
  const $=id=>document.getElementById(id), /* Aggiorna il contenuto testuale del nodo senza usare HTML. */ text=(id,s)=>$(id).textContent=s;
  const format=new Intl.DateTimeFormat('it-IT',{timeZone:'Europe/Rome',dateStyle:'medium',timeStyle:'medium'});
  /** Formatta l’orario del fix nella lingua della pagina con ripiego se manca il valore. */
  const date=s=>format.format(new Date(s));
  let map=null,marker=null,circle=null,info=null,snapshot=null,received=0,busy=false,timer=null,first=true,failed=false;
  /** Somma all’età dichiarata dall’API il tempo trascorso localmente dalla ricezione. */
  const age=()=>snapshot?.age_seconds==null?null:snapshot.age_seconds+(performance.now()-received)/1000;
  /** Presenta l’età del fix distinguendo dati recenti, datati e indisponibili. */
  function ageLabel(seconds){
    if(seconds===null)return 'Nessun fix';
    if(seconds< -5)return 'Orario GPS nel futuro';
    if(seconds<60)return Math.max(0,Math.floor(seconds))+' s fa';
    if(seconds<3600)return Math.floor(seconds/60)+' min fa';
    if(seconds<86400)return Math.floor(seconds/3600)+' h fa';
    return Math.floor(seconds/86400)+' giorni fa';
  }
  /** Crea il testo con ora, posizione e accuratezza associato al marcatore corrente. */
  function tooltip(){
    const box=document.createElement('div');box.className='gps-tooltip';
    const title=document.createElement('strong');title.textContent='Ultima rilevazione GPS';box.append(title);
    const p=snapshot.position;
    for(const value of [date(p.observed_at),ageLabel(age()),
      p.accuracy_m==null?'Accuratezza non disponibile':'Accuratezza dichiarata: '+Math.round(p.accuracy_m)+' m',
      'Ricevuta dal cloud: '+date(p.received_at)]){
      const line=document.createElement('div');line.textContent=value;box.append(line);
    }
    return box;
  }
  /** Aggiorna l’età mostrata senza richiedere ogni secondo una nuova posizione al server. */
  function updateAge(){
    if(!snapshot)return;
    const a=age();text('fix-age',ageLabel(a));$('fix-age').classList.toggle('stale',a!==null&&(a>120||a< -5));
    if(marker&&snapshot.position){
      marker.setTitle((document.getElementById('position-app').dataset.name || 'Camper')+' · GPS '+date(snapshot.position.observed_at)+' · '+ageLabel(a));
      info.setContent(tooltip());
    }
  }
  /** Aggiorna il marcatore e il centro della mappa secondo il fix e la modalità di inseguimento. */
  function draw(){
    if(!map||failed||!snapshot)return;
    const p=snapshot.position;
    if(!p){if(marker)marker.setMap(null);if(circle)circle.setMap(null);marker=null;circle=null;info?.close();$('center-camper').disabled=true;return;}
    const point={lat:p.latitude,lng:p.longitude};
    const changed=!marker||marker.getPosition().lat()!==p.latitude||marker.getPosition().lng()!==p.longitude;
    if(!marker){
      marker=new google.maps.Marker({map,position:point,icon:{url:app.dataset.icon,scaledSize:new google.maps.Size(56,64),anchor:new google.maps.Point(28,62)},optimized:false});
      info=new google.maps.InfoWindow();
      marker.addListener('click',()=>info.open({map,anchor:marker,shouldFocus:false}));
      marker.addListener('mouseover',()=>info.open({map,anchor:marker,shouldFocus:false}));
      circle=new google.maps.Circle({map,strokeColor:'#14886c',strokeOpacity:.5,strokeWeight:1,fillColor:'#14886c',fillOpacity:.10,clickable:false});
    }else marker.setPosition(point);
    circle.setCenter(point);circle.setRadius(p.accuracy_m||0);
    if(first){map.setCenter(point);map.setZoom(15);first=false;}
    else if(changed&&$('follow').checked)map.panTo(point);
    $('center-camper').disabled=false;updateAge();
  }
  /** Aggiorna i collegamenti esterni per il fix visibile, quando disponibile. */
  function links(p){
    // Plain Google Maps URLs: no API key or quota involved, open the native app on phones.
    for(const [id,url] of [['open-maps',p&&`https://www.google.com/maps/search/?api=1&query=${p.latitude},${p.longitude}`],
      ['navigate-maps',p&&`https://www.google.com/maps/dir/?api=1&destination=${p.latitude},${p.longitude}`]]){
      const link=$(id);
      if(url){link.href=url;link.removeAttribute('aria-disabled');}
      else{link.href='#';link.setAttribute('aria-disabled','true');}
    }
  }
  /** Mostra coordinate, accuratezza e ora del fix e aggiorna i controlli della mappa. */
  function render(result){
    snapshot=result;received=performance.now();
    text('fix-time',result.position?date(result.position.observed_at):'Nessuna posizione registrata');
    text('fix-accuracy',result.position?.accuracy_m==null?'—':'±'+Math.round(result.position.accuracy_m)+' m');
    text('phone-status',result.device_online?'Online':'Non raggiungibile');
    text('phone-seen',result.last_seen_at?'Ultimo contatto: '+date(result.last_seen_at):'Nessun contatto registrato');
    text('live-status',result.position?'Aggiornato automaticamente':'Nessuna posizione disponibile');
    $('live-status').classList.remove('error');links(result.position);updateAge();draw();
  }
  /** Richiede l’ultima posizione e mantiene lo stato della vista leggibile anche dopo un errore temporaneo. */
  async function refresh(){
    clearTimeout(timer);
    if(busy||document.hidden)return;
    busy=true;const controller=new AbortController(),timeout=setTimeout(()=>controller.abort(),10000);
    try{
      const r=await fetch(`/api/v1/devices/${app.dataset.device}/position`,{cache:'no-store',signal:controller.signal});
      const result=await r.json();
      if(!r.ok)throw new Error(r.status===401?'Sessione scaduta: accedi nuovamente.':result.error||'Dati non disponibili.');
      render(result);
    }catch(e){
      const reason=(e.name==='AbortError'?'Cloud non raggiungibile':e.message).replace(/[.\s]*$/,'.');
      text('live-status',reason+' I dati visibili potrebbero non essere aggiornati.');
      $('live-status').classList.add('error');text('phone-status','—');
    }finally{clearTimeout(timeout);busy=false;if(!document.hidden)timer=setTimeout(refresh,5000);}
  }
  /** Gestisce il clic nel controllo e aggiorna la vista interessata. */
  $('center-camper').addEventListener('click',()=>{if(marker)map.panTo(marker.getPosition());});
  for(const id of ['open-maps','navigate-maps'])/* Gestisce il clic nel controllo e aggiorna la vista interessata. */ $(id).addEventListener('click',e=>{if($(id).getAttribute('aria-disabled'))e.preventDefault();});
  /** Applica la nuova opzione selezionata nel controllo della pagina. */
  $('follow').addEventListener('change',()=>{if($('follow').checked&&marker)map.panTo(marker.getPosition());});
  /** Aggiorna i dati quando la pagina torna visibile, evitando interrogazioni inutili in background. */
  document.addEventListener('visibilitychange',()=>{if(document.hidden)clearTimeout(timer);else refresh();});
  /** Mostra una diagnostica coerente quando l’autenticazione di Google Maps fallisce. */
  window.gm_authFailure=()=>{failed=true;text('map-message','Google Maps non autorizzata: verifica la chiave web e le restrizioni.');};
  /** Inizializza l’aggiornamento della mappa quando l’API Google è pronta. */
  window.camperOkLiveMapReady=()=>{
    map=new google.maps.Map($('live-map'),{center:{lat:42.5,lng:12.5},zoom:5,mapTypeControl:false,streetViewControl:false,gestureHandling:'cooperative'});
    map.addListener('dragstart',()=>{$('follow').checked=false;});
    text('map-message','');draw();
  };
  const key=JSON.parse($('maps-web-key').textContent);
  if(key){const script=document.createElement('script');script.async=true;script.src='https://maps.googleapis.com/maps/api/js?'+new URLSearchParams({key,loading:'async',callback:'camperOkLiveMapReady',v:'quarterly',language:'it',region:'IT'});/* Mostra lo stato di errore quando il caricamento della libreria cartografica fallisce. */ script.onerror=()=>text('map-message','Mappa non disponibile; i dati GPS restano consultabili.');document.head.append(script);}
  else text('map-message','Chiave Google Maps web non configurata.');
  refresh();setInterval(updateAge,1000);
})();

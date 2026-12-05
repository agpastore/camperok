(() => {
  'use strict';
  const app=document.getElementById('route-app');
  if(!app) return;
  /** Seleziona il nodo della pagina a partire dal suo identificativo. */
  const $=id=>document.getElementById(id);
  const km=new Intl.NumberFormat('it-IT',{minimumFractionDigits:2,maximumFractionDigits:2});
  const integer=new Intl.NumberFormat('it-IT');
  const time=new Intl.DateTimeFormat('it-IT',{timeZone:'Europe/Rome',hour:'2-digit',minute:'2-digit'});
  /** Formatta la data civile mostrata per il percorso, senza farla slittare tra fusi orari. */
  const dayLabel=s=>new Date(s+'T12:00:00Z').toLocaleDateString('it-IT',{day:'2-digit',month:'short',year:'numeric',timeZone:'Europe/Rome'});
  let data=null,map=null,lines=[],point=null,bounds=null,requestNumber=0,controller=null,selected=null,mapFailed=false;
  /** Aggiorna il contenuto testuale del nodo senza usare HTML. */
  const text=(id,value)=>$(id).textContent=value;
  /** Rimuove tratti e marcatori precedenti prima di disegnare una nuova selezione. */
  function clearMap(){lines.forEach(line=>line.setMap(null));lines=[];if(point)point.setMap(null);point=null;bounds=null;$('fit-map').disabled=true;}
  /** Disegna le tratte in segmenti distinti e adatta l’inquadratura ai punti disponibili. */
  function draw(date=null){
    selected=date;
    document.querySelectorAll('#route-days tr').forEach(row=>row.classList.toggle('selected',row.dataset.day===date));
    text('map-title',date?'Traccia del '+dayLabel(date):'Tracce del periodo');
    if(!map||!data||mapFailed)return;
    clearMap(); bounds=new google.maps.LatLngBounds();
    let hasPoint=false;
    for(const segment of data.segments){
      if(date&&segment.date!==date)continue;
      const path=segment.points.map(([lat,lng])=>({lat,lng}));
      lines.push(new google.maps.Polyline({map,path,geodesic:true,strokeColor:'#14886c',strokeWeight:4,strokeOpacity:.9}));
      path.forEach(p=>bounds.extend(p));hasPoint=true;
    }
    const p=data.last_usable_position;
    if(!hasPoint&&p&&(!date||new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Rome',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date(p.observed_at))===date)){
      const center={lat:p.lat,lng:p.lng};
      point=new google.maps.Circle({map,center,radius:Math.max(8,p.accuracy_m),fillColor:'#14886c',fillOpacity:.3,strokeColor:'#14886c',strokeWeight:2});
      bounds.extend(center);hasPoint=true;map.setCenter(center);map.setZoom(15);
      text('map-message','Nessun tratto conteggiabile: il cerchio indica l’ultima posizione utilizzabile del periodo e la sua accuratezza dichiarata.');
    }else if(hasPoint){map.fitBounds(bounds,45);text('map-message','Le interruzioni non sono collegate. Seleziona un giorno nella tabella per isolare la sua traccia.');}
    else {text('map-message','Nessuna traccia utilizzabile per questa selezione. Il riepilogo distingue dati assenti e insufficienti.');map.setCenter({lat:42.5,lng:12.5});map.setZoom(5);}
    $('fit-map').disabled=!hasPoint;
  }
  /** Mostra chilometri, giornate, avvisi e risultato della ricerca riutilizzando i dati caricati. */
  function render(result){
    data=result; selected=null;
    text('distance',result.distance_m===null?'Non stimabile':km.format(result.distance_m/1000)+' km');
    text('samples',integer.format(result.usable_samples));
    text('samples-detail','su '+integer.format(result.samples)+' posizioni registrate');
    text('days',result.days.filter(d=>d.status!=='no_data').length+' / '+result.days.length);
    const tbody=$('route-days');tbody.replaceChildren();
    for(const day of result.days){
      const row=document.createElement('tr');row.dataset.day=day.date;
      const cell=document.createElement('td'),button=document.createElement('button');button.type='button';button.className='day-button';button.textContent=dayLabel(day.date);/* Gestisce il clic su `button` nel controllo e aggiorna la vista interessata. */ button.addEventListener('click',()=>draw(day.date));cell.append(button);row.append(cell);
      const distance=document.createElement('td');distance.textContent=day.distance_m===null?'—':km.format(day.distance_m/1000);row.append(distance);
      const times=document.createElement('td');times.textContent=day.first_at?time.format(new Date(day.first_at))+'–'+time.format(new Date(day.last_at)):'—';row.append(times);
      const quality=document.createElement('td'),badge=document.createElement('span');badge.className='quality-badge'+(day.status==='insufficient'?' warning':'');badge.textContent=({no_data:'Nessun dato',insufficient:'Dati insufficienti',partial:'Stima parziale'})[day.status];quality.append(badge);row.append(quality);tbody.append(row);
    }
    const rejected=result.samples-result.usable_samples;
    text('quality-note',result.notice+' '+integer.format(rejected)+' posizioni escluse per qualità; '+integer.format(result.reasons.gap||0)+' interruzioni oltre 2 minuti.');
    text('route-status',result.samples||result.accepted_pairs?'Storico aggiornato · '+dayLabel(result.from_date)+' – '+dayLabel(result.to_date):'Nessuna posizione registrata nel periodo selezionato.');
    $('all-days').disabled=false;draw();
  }
  /** Carica il percorso per le date richieste e aggiorna la vista solo con la risposta ancora pertinente. */
  async function load(){
    const n=++requestNumber;if(controller)controller.abort();controller=new AbortController();
    data=null;clearMap();$('all-days').disabled=true;$('route-status').classList.remove('error');
    text('distance','—');text('samples','—');text('days','—');text('samples-detail','Nel periodo selezionato');
    text('route-status','Caricamento dello storico…');$('load-routes').disabled=true;
    $('route-days').replaceChildren();text('quality-note','In attesa del nuovo periodo.');
    try{
      const query=new URLSearchParams({from_date:$('from-date').value,to_date:$('to-date').value});
      const response=await fetch(`/api/v1/devices/${app.dataset.device}/routes?${query}`,{cache:'no-store',signal:controller.signal});
      if(n!==requestNumber)return;
      const result=await response.json();
      if(!response.ok)throw new Error(response.status===401?'Sessione scaduta: accedi nuovamente dalla dashboard.':result.error||'Impossibile caricare lo storico.');
      if(n!==requestNumber)return;render(result);
    }catch(error){if(n!==requestNumber||error.name==='AbortError')return;text('route-status',error.message||'Connessione non disponibile.');$('route-status').classList.add('error');text('map-message','Nessun risultato mostrato: riprova il caricamento.');}
    finally{if(n===requestNumber)$('load-routes').disabled=false;}
  }
  /** Intercetta l’invio del modulo e avvia l’aggiornamento previsto dalla pagina. */
  $('route-filter').addEventListener('submit',event=>{event.preventDefault();load();});
  /** Gestisce il clic nel controllo e aggiorna la vista interessata. */
  $('all-days').addEventListener('click',()=>draw());
  /** Gestisce il clic nel controllo e aggiorna la vista interessata. */
  $('fit-map').addEventListener('click',()=>{if(map&&bounds){map.fitBounds(bounds,45);if(map.getZoom()>17)map.setZoom(17);}});
  document.querySelectorAll('[data-days]').forEach(button=>/* Gestisce il clic su `button` nel controllo e aggiorna la vista interessata. */ button.addEventListener('click',()=>{
    const today=new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Rome',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
    const first=new Date(today+'T12:00:00Z');first.setUTCDate(first.getUTCDate()-Number(button.dataset.days)+1);
    $('from-date').value=first.toISOString().slice(0,10);$('to-date').value=today;load();
  }));
  /** Mostra una diagnostica coerente quando l’autenticazione di Google Maps fallisce. */
  window.gm_authFailure=()=>{mapFailed=true;text('map-message','Google Maps non autorizzata: verifica chiave web, API e restrizioni del dominio. Il riepilogo resta disponibile.');};
  /** Disegna i percorsi quando la mappa è finalmente disponibile. */
  window.camperOkMapReady=()=>{
    map=new google.maps.Map($('route-map'),{center:{lat:42.5,lng:12.5},zoom:5,mapTypeControl:false,streetViewControl:false,fullscreenControl:true,gestureHandling:'cooperative'});
    text('map-message','Mappa pronta.');if(data)draw(selected);
  };
  const key=JSON.parse($('maps-web-key').textContent);
  if(key){const script=document.createElement('script');script.async=true;script.src='https://maps.googleapis.com/maps/api/js?'+new URLSearchParams({key,loading:'async',callback:'camperOkMapReady',v:'quarterly',language:'it',region:'IT'});/* Mostra lo stato di errore quando il caricamento della libreria cartografica fallisce. */ script.onerror=()=>text('map-message','Mappa non disponibile. Puoi comunque consultare il riepilogo.');document.head.append(script);}
  else text('map-message','Chiave Google Maps web non configurata. Il riepilogo resta disponibile.');
  load();
})();

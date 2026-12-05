(() => {
  'use strict';
  const app=document.getElementById('telemetry-app');if(!app)return;
  /** Seleziona il nodo della pagina a partire dal suo identificativo. */
  const $=id=>document.getElementById(id),C=window.CamperTelemetryChart;
  const base=`/api/v1/devices/${app.dataset.device}/telemetry`;
  const format=new Intl.DateTimeFormat('it-IT',{timeZone:'Europe/Rome',dateStyle:'short',timeStyle:'medium'});
  const clock=new Intl.DateTimeFormat('it-IT',{timeZone:'Europe/Rome',timeStyle:'medium'});
  const shortTime=new Intl.DateTimeFormat('it-IT',{timeZone:'Europe/Rome',day:'2-digit',month:'2-digit',hour:'2-digit',minute:'2-digit'});
  const number=new Intl.NumberFormat('it-IT',{maximumFractionDigits:2});
  /** Formatta una misura e la sua unità, distinguendo dati nulli da letture reali pari a zero. */
  const value=(v,unit='')=>v==null?'—':number.format(v)+(unit?' '+unit:'');
  /** Formatta l’ora di acquisizione per i campioni e le tabelle della vista Energia. */
  const when=s=>format.format(new Date(s));
  /** Crea un nodo della pagina e assegna al contenuto soltanto testo, evitando l’interpretazione HTML. */
  const node=(tag,content,cls)=>{const e=document.createElement(tag);if(content!=null)e.textContent=content;if(cls)e.className=cls;return e;};
  let snapshot=null,loadedAt=0,liveBusy=false,liveFailed=false,liveTimer=null,historyGeneration=0;
  let historyAbort=null,rowsAbort=null,rowGeneration=0,selection=null,pageCursors=[null],page=0,nextCursor=null,rowsBusy=false,rowsStale=false,lastHistory=null,chartWidth=0;
  /** Seleziona le metriche da mostrare nella sintesi di una sorgente. */
  const primaryKeys=kind=>kind==='bms'?['voltage','current','charge_percent']:kind==='solar'?['voltage','charge_current','pv_power']:['voltage_1','current_1'];
  /** Associa un errore di lettura al messaggio mostrato nel pannello Energia. */
  const errorLabel=kind=>kind==='bms'?'Protezioni BMS':'Errore';
  /** Costruisce la chiave stabile della sorgente usata nei controlli di selezione. */
  const sourceKey=s=>s.kind+':'+s.source_id;
  /** Restituisce il nome leggibile di una sorgente di energia. */
  const sourceLabel=s=>s.label+' · '+s.source_id.slice(0,8);
  /** Aggiorna l’avviso di caricamento, assenza dati o errore della vista. */
  function status(id,message,error=false){$(id).textContent=message;$(id).classList.toggle('error',error);}
  /** Richiede dati di telemetria autenticati, tratta gli errori HTTP e restituisce il JSON. */
  async function fetchData(url,signal){
    const r=await fetch(url,{cache:'no-store',signal});
    if(r.status===401)throw new Error('Sessione scaduta: accedi nuovamente dalla dashboard.');
    let body;try{body=await r.json();}catch{throw new Error('Risposta non disponibile. Riprova tra poco.');}
    if(!r.ok)throw new Error(body.error||'Impossibile caricare i dati.');return body;
  }
  /** Mostra l’età del dato e marca la misura come datata oltre la soglia prevista. */
  function ageLabel(age){
    if(age < -5)return 'Orario della misura nel futuro';
    if(age<60)return Math.max(0,Math.floor(age))+' s fa';
    if(age<3600)return Math.floor(age/60)+' min fa';
    if(age<86400)return Math.floor(age/3600)+' h fa';
    const days=Math.floor(age/86400); return days+(days===1?' giorno fa':' giorni fa');
  }
  /** Aggiorna le etichette di freschezza delle misure mentre scorre il tempo nella pagina. */
  function updateAges(){
    if(!snapshot)return;
    for(const s of snapshot.sources){
      const card=document.querySelector(`[data-source="${sourceKey(s)}"]`);if(!card)continue;
      const age=s.age_seconds+(performance.now()-loadedAt)/1000;
      const state=C.freshness(age,snapshot.fresh_seconds);
      const badge=card.querySelector('.energy-badge');badge.className='energy-badge '+(liveFailed?'unverified':state);
      badge.textContent=liveFailed?'Verifica non riuscita':({fresh:'Dato recente',stale:'Non aggiornato',future:'Orario da verificare'})[state];
      const time=card.querySelector('.energy-card-time');time.textContent=ageLabel(age);time.title=when(s.latest.observed_at);
    }
  }
  /** Costruisce le schede delle ultime letture senza presentare come attuale un valore troppo vecchio. */
  function renderLive(){
    const cards=$('live-sources');cards.replaceChildren();
    if(!snapshot.sources.length){cards.append(node('p','Nessuna lettura ricevuta dagli apparati. I dati compariranno dopo la prima trasmissione.','muted'));return;}
    for(const s of snapshot.sources){
      const card=node('article',null,'energy-card');card.dataset.source=sourceKey(s);
      const top=node('div',null,'energy-card-top');const heading=node('div');heading.append(node('h3',s.label));
      if(snapshot.sources.filter(x=>x.kind===s.kind).length>1)heading.append(node('small','Sorgente '+s.source_id.slice(0,8),'muted'));
      top.append(heading,node('span','', 'energy-badge'));card.append(top);
      const keys=primaryKeys(s.kind);
      const values=node('div',null,'energy-card-values');
      for(const key of keys){const meta=s.metrics.find(x=>x.key===key),item=node('div');item.append(node('strong',value(s.latest.values[key],meta.unit)),node('small',meta.label));values.append(item);}
      const foot=node('div',null,'energy-card-foot'),meta=node('p',null,'energy-card-meta');
      meta.append(node('span',s.latest.state_label+(s.latest.error?' · '+errorLabel(s.kind)+' '+s.latest.error:''),'energy-card-state'+(s.latest.error?' energy-card-error':'')),node('span','', 'energy-card-time'));
      const action=node('button','Storico','energy-source-action secondary');action.type='button';/* Gestisce il clic su `action` nel controllo e aggiorna la vista interessata. */ action.addEventListener('click',()=>{$('source').value=sourceKey(s);loadHistory();$('energy-filter').scrollIntoView({behavior:'smooth',block:'start'});});foot.append(meta,action);card.append(values,foot);cards.append(card);
    }
    updateAges();
  }
  /** Allinea le opzioni del selettore alle sorgenti note mantenendo la selezione ancora valida. */
  function refreshOptions(){
    const select=$('source'),old=select.value;
    const keys=snapshot.sources.map(sourceKey);
    if(Array.from(select.options).map(o=>o.value).join('|')!==keys.join('|')){
      select.replaceChildren();for(const s of snapshot.sources){const option=node('option',sourceLabel(s));option.value=sourceKey(s);select.append(option);}
      if(keys.includes(old))select.value=old;
    }
    select.disabled=!keys.length;$('load-history').disabled=!keys.length;
    if(keys.length&&!selection)loadHistory();
  }
  /** Rilegge le ultime letture e aggiorna schede, sorgenti e stato della richiesta. */
  async function loadLive(){
    if(liveBusy||document.hidden)return;liveBusy=true;$('refresh-live').disabled=true;
    try{
      const data=await fetchData(base+'/latest');snapshot=data;loadedAt=performance.now();liveFailed=false;
      renderLive();refreshOptions();status('live-status','Verificati alle '+clock.format(new Date(data.checked_at))+' · aggiornamento automatico ogni 15\u00a0s');
    }catch(error){liveFailed=true;updateAges();status('live-status',error.message+' I valori precedenti, se presenti, non sono confermati.',true);}
    finally{liveBusy=false;$('refresh-live').disabled=false;}
  }
  const colors=['var(--chart-1)','var(--chart-2)','var(--chart-3)'];
  /** Crea un elemento nel namespace SVG e imposta gli attributi del grafico. */
  const svgNode=(tag,attrs={})=>{const e=document.createElementNS('http://www.w3.org/2000/svg',tag);for(const [k,v] of Object.entries(attrs))e.setAttribute(k,v);return e;};
  /** Disegna assi e serie separando le tratte interrotte, poi configura l’ispezione dei campioni. */
  function chart(data,group,title){
    const metrics=data.metrics.filter(m=>m.group===group),section=node('div',null,'energy-chart');section.append(node('h4',title));
    const visible=metrics.filter(m=>data.buckets.some(b=>C.finite(b.values[m.key]?.avg)));
    if(!visible.length){section.append(node('p','Nessuna misura disponibile nel periodo.','energy-chart-empty'));return section;}
    const legend=node('div',null,'energy-legend');visible.forEach((m,i)=>{const label=node('span'),line=node('i');line.style.background=colors[i%colors.length];label.append(line,document.createTextNode(m.label));legend.append(label);});section.append(legend);
    // Drawn at the on-screen width so labels keep a readable size on phones.
    const W=chartWidth,narrow=W<600,H=narrow?190:230;
    const svg=svgNode('svg',{viewBox:`0 0 ${W} ${H}`,role:'img',tabindex:'0','aria-label':title+'. Usa le frecce sinistra e destra per leggere le misure.'});
    const left=narrow?46:62,right=W-(narrow?14:25),top=14,bottom=H-42;
    const first=Date.parse(data.start_utc),last=Date.parse(data.end_utc_exclusive);
    const [lo,hi]=C.range(data.buckets,visible.map(m=>m.key));
    /** Converte il tempo del campione in una coordinata orizzontale del grafico. */
    const x=v=>left+(v-first)/(last-first)*(right-left),/* Converte la misura in una coordinata verticale del grafico. */ y=v=>bottom-(v-lo)/(hi-lo)*(bottom-top);
    for(let i=0;i<5;i++){
      const v=lo+(hi-lo)*i/4,yy=y(v);svg.append(svgNode('line',{x1:left,x2:right,y1:yy,y2:yy,class:'chart-grid'}));
      const label=svgNode('text',{x:left-9,y:yy+4,'text-anchor':'end',class:'chart-label'});label.textContent=value(v);svg.append(label);
      if(narrow&&i%2)continue;
      const t=first+(last-first)*i/4,axis=svgNode('text',{x:x(t),y:bottom+27,'text-anchor':i===0?'start':i===4?'end':'middle',class:'chart-label'});axis.textContent=shortTime.format(new Date(t));svg.append(axis);
    }
    visible.forEach((m,i)=>{
      const color=colors[i%colors.length];for(const run of C.runs(data.buckets,m.key)){
        svg.append(svgNode('path',{d:run.map((p,j)=>`${j?'L':'M'}${x(p.x).toFixed(2)},${y(p.y).toFixed(2)}`).join(' '),stroke:color,class:'chart-line'}));
        for(const p of run){if(run.length===1||data.buckets.length<160)svg.append(svgNode('circle',{cx:x(p.x),cy:y(p.y),r:run.length===1?3:2,fill:color}));}
      }
    });
    const cross=svgNode('line',{x1:left,x2:left,y1:top,y2:bottom,class:'chart-hover',visibility:'hidden'});svg.append(cross);
    const readout=node('div','','energy-chart-readout');readout.setAttribute('aria-live','polite');
    let index=0;
    /** Mostra il campione selezionato dal puntatore o dalla tastiera e la relativa ora. */
    function inspect(n){index=Math.max(0,Math.min(data.buckets.length-1,n));const b=data.buckets[index];if(!b)return;
      cross.setAttribute('x1',x(C.midpoint(b)));cross.setAttribute('x2',x(C.midpoint(b)));cross.setAttribute('visibility','visible');
      readout.textContent=when(b.first_at)+(b.first_at!==b.last_at?' – '+when(b.last_at):'')+' · '+visible.map(m=>{
        const v=b.values[m.key];return m.label+': '+value(v.avg,m.unit)+(v.count?' (min '+value(v.min)+', max '+value(v.max)+')':'');
      }).join(' · ')+` · ${b.count} letture`;
    }
    /** Sposta l’indicatore sul campione del grafico più vicino al puntatore. */
    svg.addEventListener('pointermove',event=>{const rect=svg.getBoundingClientRect();const target=first+(((event.clientX-rect.left)/rect.width*W-left)/(right-left))*(last-first);let nearest=0;data.buckets.forEach((b,i)=>{if(Math.abs(C.midpoint(b)-target)<Math.abs(C.midpoint(data.buckets[nearest])-target))nearest=i;});inspect(nearest);});
    /** Prepara il controllo all’interazione da tastiera quando riceve il focus. */
    svg.addEventListener('focus',()=>inspect(index));/* Rende l’interazione disponibile anche dalla tastiera e applica il comando corrispondente al tasto. */ svg.addEventListener('keydown',e=>{if(e.key==='ArrowRight'||e.key==='ArrowLeft'){e.preventDefault();inspect(index+(e.key==='ArrowRight'?1:-1));}});
    section.append(svg,readout);return section;
  }
  /** Ridisegna i grafici delle metriche selezionate usando i dati già caricati. */
  function renderCharts(data){
    chartWidth=Math.round(Math.min(900,Math.max(300,$('energy-charts').clientWidth-24)));
    $('energy-charts').replaceChildren();
    const groups=[['voltage','Tensione · V'],['current',data.kind==='bms'?'Corrente netta · A':'Corrente di carica · A']];if(data.kind==='solar')groups.push(['power','Potenza solare · W']);if(data.kind==='bms')groups.push(['soc','Carica · %'],['temperature','Temperatura · °C']);
    for(const [group,title] of groups)$('energy-charts').append(chart(data,group,title));
  }
  /** Rappresenta la risposta aggregata nel periodo e aggiorna i grafici della sorgente scelta. */
  function renderHistory(data){
    lastHistory=data;$('history-stats').replaceChildren();
    for(const [n,label] of [[number.format(data.samples),'Letture registrate'],[`${data.bucket_seconds/60} min`,'Intervallo delle medie'],[number.format(new Set(data.buckets.map(b=>b.segment)).size),'Tratti continui']]){
      const box=node('div');box.append(node('strong',n),node('small',label));$('history-stats').append(box);
    }
    renderCharts(data);
    /** Converte il valore della data usata dai filtri della vista Energia. */
    const day=d=>d.split('-').reverse().join('/');
    status('history-status',data.samples?'Periodo '+day(data.from_date)+(data.to_date!==data.from_date?' – '+day(data.to_date):''):'Nessuna lettura nel periodo selezionato.');
    $('chart-note').textContent=`Linee interrotte nelle pause oltre ${data.gap_seconds} s. Tocca un grafico, o usa le frecce, per leggere media, minimo e massimo.`;
  }
  /** Legge sorgente, tipo e intervallo selezionati nei controlli della pagina. */
  function getSelection(){const [kind,id]=$('source').value.split(':');return {kind,id,from:$('from-date').value,to:$('to-date').value};}
  /** Costruisce la URL di storia o righe con i filtri corrispondenti alla selezione. */
  const endpoint=(s,path)=>base+`/${s.kind}/${s.id}/${path}?`+new URLSearchParams({from_date:s.from,to_date:s.to});
  /** Richiede la serie storica per la selezione corrente e impedisce risposte tardive incoerenti. */
  async function loadHistory(){
    if(!$('source').value)return;
    const generation=++historyGeneration;historyAbort?.abort();historyAbort=new AbortController();rowsAbort?.abort();++rowGeneration;
    selection=getSelection();page=0;pageCursors=[null];nextCursor=null;lastHistory=null;
    $('history-stats').replaceChildren();$('energy-charts').replaceChildren();$('energy-table-body').replaceChildren();$('row-count').textContent='';
    status('history-status','Caricamento dello storico…');$('load-history').disabled=true;updatePageButtons();
    // Raw readings are fetched only when their panel is open.
    rowsStale=true;if($('rows-panel').open)loadRows();else status('rows-status','Le letture si caricano all’apertura, 100 per pagina.');
    try{const result=await fetchData(endpoint(selection,'history'),historyAbort.signal);if(generation===historyGeneration)renderHistory(result);}
    catch(error){if(generation!==historyGeneration||error.name==='AbortError')return;status('history-status',error.message,true);$('chart-note').textContent='Nessun grafico mostrato per questa richiesta.';}
    finally{if(generation===historyGeneration)$('load-history').disabled=false;}
  }
  /** Abilita le azioni di navigazione secondo i cursori disponibili e lo stato della richiesta. */
  function updatePageButtons(){$('previous-page').disabled=rowsBusy||page===0;$('next-page').disabled=rowsBusy||!nextCursor;$('page-number').textContent='Pagina '+(page+1);}
  /** Costruisce le righe della tabella dei campioni mantenendo unità e campi non disponibili. */
  function renderRows(data,s){
    const source=snapshot?.sources.find(x=>x.kind===s.kind&&x.source_id===s.id);if(!source)return;
    const keys=primaryKeys(s.kind);
    const head=node('tr');for(const label of ['Rilevata il',...keys.map(k=>source.metrics.find(m=>m.key===k).label),'Fase',''])head.append(node('th',label));$('energy-table-head').replaceChildren(head);
    const body=$('energy-table-body');body.replaceChildren();
    for(const row of data.rows){
      const tr=node('tr');tr.append(node('td',when(row.observed_at)));
      for(const k of keys)tr.append(node('td',value(row.values[k],source.metrics.find(m=>m.key===k).unit)));
      tr.append(node('td',row.state_label+(row.error?' · '+errorLabel(s.kind)+' '+row.error:'')));
      const td=node('td'),details=node('details'),summary=node('summary','Dettagli'),dl=node('dl');details.append(summary);
      const entries=[['Ricevuta dal cloud',when(row.received_at)],...source.metrics.map(m=>[m.label,value(row.values[m.key],m.unit)]),[errorLabel(s.kind),row.error==null?'Non disponibile':String(row.error)],['Segnale Bluetooth',value(row.rssi,'dBm')]];
      if(s.kind==='bms'){
        const d=row.details||{};
        entries.push(['Temperature',Array.isArray(d.temperatures)&&d.temperatures.length?d.temperatures.map(v=>value(v,'°C')).join(' · '):'—'],
          ['Numero celle',value(d.cell_count)],['Versione software BMS',d.software_version==null?'—':(d.software_version>>4)+'.'+(d.software_version&15)],
          ['Stato MOS (bitmask)',value(d.fet_bits)],['Bilanciamento (bitmask)',value(d.balance_bits)]);
      }
      for(const [label,v] of entries)dl.append(node('dt',label),node('dd',v));details.append(dl);td.append(details);tr.append(td);body.append(tr);
    }
    $('row-count').textContent='· '+data.rows.length+' in questa pagina';
    status('rows-status',data.rows.length?'Dalla più recente · selezione acquisita alle '+when(data.snapshot_at):'Nessuna lettura in questa pagina.');
    nextCursor=data.next_cursor;
  }
  /** Carica una pagina della tabella per la sorgente corrente e conserva i riferimenti di paginazione. */
  async function loadRows(){
    rowsStale=false;const s={...selection},n=++rowGeneration;rowsAbort?.abort();rowsAbort=new AbortController();rowsBusy=true;nextCursor=null;updatePageButtons();
    $('energy-table-body').replaceChildren();$('row-count').textContent='';status('rows-status','Caricamento delle letture…');
    try{const result=await fetchData(endpoint(s,'rows')+(pageCursors[page]?'&cursor='+encodeURIComponent(pageCursors[page]):''),rowsAbort.signal);if(n===rowGeneration)renderRows(result,s);}
    catch(error){if(n!==rowGeneration||error.name==='AbortError')return;status('rows-status',error.message,true);}
    finally{if(n===rowGeneration){rowsBusy=false;updatePageButtons();}}
  }
  /** Intercetta l’invio del modulo e avvia l’aggiornamento previsto dalla pagina. */
  $('energy-filter').addEventListener('submit',e=>{e.preventDefault();loadHistory();});
  /** Gestisce il clic nel controllo e aggiorna la vista interessata. */
  $('previous-page').addEventListener('click',()=>{if(page>0&&!rowsBusy){page--;loadRows();}});
  /** Gestisce il clic nel controllo e aggiorna la vista interessata. */
  $('next-page').addEventListener('click',()=>{if(nextCursor&&!rowsBusy){pageCursors[page+1]=nextCursor;page++;loadRows();}});
  $('refresh-live').addEventListener('click',loadLive);
  /** Aggiorna la vista quando viene aperto o chiuso il pannello dei dettagli. */
  $('rows-panel').addEventListener('toggle',()=>{if($('rows-panel').open&&rowsStale&&selection)loadRows();});
  let resizeTimer=null;
  /** Ricalcola la rappresentazione quando cambiano le dimensioni disponibili. */
  window.addEventListener('resize',()=>{clearTimeout(resizeTimer);resizeTimer=setTimeout(()=>{if(lastHistory&&Math.abs($('energy-charts').clientWidth-24-chartWidth)>40)renderCharts(lastHistory);},200);});
  document.querySelectorAll('[data-days]').forEach(button=>/* Gestisce il clic su `button` nel controllo e aggiorna la vista interessata. */ button.addEventListener('click',()=>{
    const today=new Intl.DateTimeFormat('en-CA',{timeZone:'Europe/Rome',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
    const first=new Date(today+'T12:00:00Z');first.setUTCDate(first.getUTCDate()-Number(button.dataset.days)+1);
    $('from-date').value=first.toISOString().slice(0,10);$('to-date').value=today;loadHistory();
  }));
  /** Aggiorna i dati quando la pagina torna visibile, evitando interrogazioni inutili in background. */
  document.addEventListener('visibilitychange',()=>{if(!document.hidden)loadLive();});
  liveTimer=setInterval(loadLive,15000);setInterval(updateAges,1000);loadLive();
})();

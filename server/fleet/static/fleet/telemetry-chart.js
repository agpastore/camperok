/* Pure helpers shared by the browser renderer and Node regression tests. */
(function(root){
  'use strict';
  /** Riconosce misure numeriche finite senza confondere zero con un campione assente. */
  const finite=v=>typeof v==='number'&&Number.isFinite(v);
  /** Ricava la posizione temporale del dato nel bucket o usa direttamente il tempo osservato, quando fornito. */
  const midpoint=b=>(Date.parse(b.first_at)+Date.parse(b.last_at))/2;
  /** Suddivide i campioni in sequenze continue senza disegnare collegamenti in corrispondenza delle lacune. */
  function runs(buckets,key){
    const out=[];let current=null,segment=null;
    for(const b of buckets){
      const value=b.values[key]?.avg;
      if(!finite(value)){current=null;segment=null;continue;}
      if(current===null||segment!==b.segment){current=[];out.push(current);}
      current.push({x:midpoint(b),y:value,bucket:b});segment=b.segment;
    }
    return out;
  }
  /** Calcola un intervallo verticale leggibile anche con misure tutte uguali o tutte assenti. */
  function range(buckets,keys){
    const values=[];
    for(const b of buckets)for(const k of keys)if(finite(b.values[k]?.avg))values.push(b.values[k].avg);
    if(!values.length)return null;
    let low=Math.min(...values),high=Math.max(...values);
    const pad=high===low?Math.max(Math.abs(high)*.05,.1):(high-low)*.12;
    return [low-pad,high+pad];
  }
  /** Classifica l’età della misura considerando il tempo trascorso e l’eventuale orario futuro. */
  function freshness(age,limit){return age < -5?'future':age>limit?'stale':'fresh';}
  const api={finite,midpoint,runs,range,freshness};
  if(typeof module==='object'&&module.exports)module.exports=api;else root.CamperTelemetryChart=api;
})(typeof window==='object'?window:globalThis);

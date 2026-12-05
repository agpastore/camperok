/* Requires Playwright and scripts/preview_web.py on localhost:8018.
 * Uses only synthetic local records. Never run against production.
 * NODE_PATH can point to an isolated npm installation outside the repository.
 */
const {chromium}=require('playwright');
const assert=require('node:assert/strict');const path=require('node:path');const fs=require('node:fs');
const base='http://127.0.0.1:8018';
const output=path.join(__dirname,'../artifacts/web-redesign');
const {device,date}=JSON.parse(fs.readFileSync(path.join(__dirname,'../artifacts/telemetry-fixture.json')));
const root=`/devices/${device}`;
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.PLAYWRIGHT_CHROMIUM_PATH,headless:true});
 const errors=[],results=[];
 /** Effettua il login nell’anteprima usando esclusivamente il profilo sintetico di prova. */
 async function login(page){
  await page.goto(base+'/accounts/login/');
  await page.locator('[name=username]').fill('web-demo');await page.locator('[name=password]').fill('local-fixture-only-not-real');
  await page.getByRole('button',{name:'Entra in CamperOk'}).click();await page.waitForURL(base+'/');
 }
 /** Seleziona il tema dal controllo desktop o dal menu mobile. */
 async function chooseTheme(page,value){
  // Desktop: sidebar selector. Mobile: inside the «Altro» sheet of the tab bar.
  if(!await page.locator('.sidebar .theme-choice').isVisible())await page.locator('.tab-more summary').click();
  await page.locator('.theme-choice:visible').first().selectOption(value);
 }
 /** Acquisisce uno screenshot dopo aver lasciato completare il rendering della vista. */
 async function shot(page,name){await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));await page.screenshot({path:path.join(output,name+'.png'),fullPage:true,animations:'disabled'});}
 /** Verifica che la pagina non sfori la larghezza della finestra di prova. */
 async function fit(page,label){
  const size=await page.evaluate(()=>({viewport:innerWidth,document:document.documentElement.scrollWidth}));
  assert.ok(size.document<=size.viewport,`${label}: page overflow ${JSON.stringify(size)}`);
 }
 try {
 for(const width of [1440,390,320]){
  const context=await browser.newContext({viewport:{width,height:900},colorScheme:'light'});
  const page=await context.newPage();page.on('pageerror',e=>errors.push(e.message));
  await page.goto(base+'/accounts/login/');await fit(page,'login '+width);
  if(width!==320)await shot(page,`login-${width}-light`);
  await login(page);
  for(const theme of ['light','dark']){
   await chooseTheme(page,theme);
   await page.reload();assert.equal(await page.locator('html').getAttribute('data-theme'),theme);
   const pages=[['dashboard','/'],['position',root+'/position/'],['routes',root+'/routes/'],['telemetry',root+'/telemetry/'],['events',root+'/events/'],['notifications',root+'/notifications/'],['access',root+'/access/'],['users','/users/']];
   for(const [name,url] of pages){
    await page.goto(base+url);
    assert.equal(await page.locator('html').getAttribute('data-theme'),theme);
    if(name==='dashboard'){
     await page.waitForFunction(()=>document.querySelector('.state').textContent.startsWith('NON ATTIVO'));
     assert.ok(await page.locator('.command').isDisabled());
    }
    if(name==='position')await page.waitForFunction(()=>!document.querySelector('#live-status').textContent.includes('Connessione al cloud'));
    if(name==='routes')await page.waitForFunction(()=>!document.querySelector('#route-status').textContent.includes('Caricamento'));
    if(name==='telemetry'){
     await page.waitForSelector('.energy-card');assert.equal(await page.locator('.energy-card').count(),3);
     await page.locator('#from-date').fill(date);await page.locator('#to-date').fill(date);
     await page.locator('#load-history').click();await page.waitForSelector('.chart-line',{state:'attached'});
     await page.locator('#source').selectOption({index:2});
     await page.locator('#load-history').click();
     await page.waitForFunction(()=>!document.querySelector('#history-status').textContent.includes('Caricamento'));
    }
    await fit(page,`${name} ${width} ${theme}`);
    if(width!==320)await shot(page,`${name}-${width}-${theme}`);
    results.push({name,width,theme,status:'passed'});
   }
   // Date/type filters and event detail use real local Django forms and records.
   await page.goto(base+root+'/events/?kind=movement_started');
   await page.locator('.event-list a').first().click();
   await page.getByText('Dati tecnici').click();await fit(page,'event detail');
   if(width!==320)await shot(page,`event-detail-${width}-${theme}`);
   await page.goto(base+'/users/');await page.getByRole('link',{name:'web-demo',exact:true}).click();await fit(page,'user edit');
  }
  await context.close();
 }
 // Theme follows OS, manual override is retained. Simulated own-API failures never mutate records.
 const context=await browser.newContext({viewport:{width:390,height:844},colorScheme:'dark'});
 const page=await context.newPage();await login(page);
 assert.equal(await page.locator('html').getAttribute('data-theme'),'dark');
 await page.emulateMedia({colorScheme:'light'});await page.waitForFunction(()=>document.documentElement.dataset.theme==='light');
 await chooseTheme(page,'dark');await page.emulateMedia({colorScheme:'light'});
 assert.equal(await page.locator('html').getAttribute('data-theme'),'dark');
 await page.route('**/api/v1/devices',route=>route.fulfill({status:503,contentType:'application/json',body:'{}'}));
 await page.reload();await page.waitForFunction(()=>document.querySelector('.state').textContent==='Stato non verificato');
 assert.ok(await page.locator('.command').isDisabled());await shot(page,'dashboard-unavailable-mobile');
 await page.unroute('**/api/v1/devices');
 const d=(await (await page.request.get(base+'/api/v1/devices')).json())[0];
 await page.route('**/api/v1/devices',route=>route.fulfill({json:[{...d,armed:true,last_seen_at:new Date().toISOString(),tracking_active:true,state_version:26,tracking_state_version:26,movement_status:{phase:'alarm',radius_m:50}}]}));
 await page.reload();await page.waitForSelector('[data-phase=alarm]');await shot(page,'dashboard-alarm-mobile');
 // Verify command payload/concurrency and feedback without contacting the command endpoint.
 let command;
 await page.route('**/commands',async route=>{if(route.request().method()==='POST'){command=route.request().postDataJSON();await route.fulfill({json:{status:'queued'}});}else await route.continue();});
 await page.locator('.command[data-armed=false]').click();await page.locator('#disarm-dialog button[value=confirm]').click();
 await page.waitForFunction(()=>document.querySelector('.feedback').textContent.includes('attendo la conferma'));
 assert.deepEqual(command,{armed:false,expected_state_version:26});
 assert.equal(await page.locator('.state').textContent(),'ALLARME'); // No optimistic disarm.
 await context.close();
 assert.deepEqual(errors,[]);
 fs.writeFileSync(path.join(output,'ui-results.json'),JSON.stringify({checks:results,theme:'passed',offline:'passed',command_confirmation:'passed',js_errors:errors},null,2));
 console.log(`${results.length} page/viewport/theme checks passed; detail pages, persistence, system theme, API failure and command confirmation passed.`);
 }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});

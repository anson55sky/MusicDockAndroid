// 在隔离的测试页中执行，需先加载完整播放器。脚本会改变当前页的列表、播放状态和队列。
// 仅写控制台，不请求线上音源、不新增下载任务。
(() => {
const log=(...items)=>console.log(JSON.stringify(items));
const wait=n=>new Promise(r=>setTimeout(r,n));
const next=()=>new Promise(r=>requestAnimationFrame(r));
const byId=id=>document.getElementById(id);
const errors=[];
window.addEventListener("error",e=>{errors.push(e.message);log("error",e.message,e.lineno)});
window.addEventListener("unhandledrejection",e=>log("reject",String(e.reason)));
(async()=>{
 await wait(1700);
 const a=byId("audio");
 a.muted=true;
 let draws=0;
 const proto=WebGLRenderingContext.prototype, draw=proto.drawArrays;
 proto.drawArrays=function(...args){draws++;return draw.apply(this,args)};
 await a.play();
 await wait(650);
 log('start',document.hidden,innerWidth,innerHeight,state.view,document.documentElement.className,byId("orb").className,state.sources.length);
 let start=performance.now(),then=start,frames=[],count=draws;
 while(performance.now()-start<3900){
  await next();
  const n=performance.now();frames.push(n-then);then=n;
 }
 const dur=(then-start)*.001;
 log("fps",(draws-count)/dur,frames.length/dur,frames.sort((a,b)=>a-b)[Math.floor(frames.length*.95)],a.currentTime,document.hidden);
 document.querySelectorAll(".verse")[2]?.click();
 await wait(400);log("seek",a.currentTime,state.lyrics.lines.length);a.pause();
 switchView("library");await wait(550);
 const rows=byId("libraryList"), filter=byId("libraryFilter");
 const data=Array.from({length:500},(_,i)=>({id:i+1,source:"netease",uid:"netease:"+i,source_id:String(i),title:"海边的夜晚 "+(i+1),album:i%3?"秋天":"冬天",artists:["音乐坞"],artist_text:"音乐坞",created_at:"2026-12-01T18:36:54",size:43005712,exists:true,quality:"flac",max_quality:"flac",max_quality_label:"无损",duration:180,cover_url:""}));
 state.library=data;let t=performance.now();renderLibrary();
 log("mount",performance.now()-t,rows.offsetHeight,rows.querySelectorAll(".lib-row").length);
 const script=[],layout=[],delay=[],heights=[];
 for(const value of ["海","海边","海边的","海边","海","", "秋","秋天","秋","", "冬","冬天","冬","", "晚 2","晚 ","晚 1","晚",""]){
  await next();filter.value=value;
  const begin=performance.now();
  filter.dispatchEvent(new Event("input",{bubbles:true}));
  script.push(performance.now()-begin);
  heights.push(rows.offsetHeight); layout.push(performance.now()-begin);
  await next();delay.push(performance.now()-begin);
 }
 log("filter",script,layout,delay,heights);
 window.scrollTo({top:document.body.scrollHeight,behavior:"instant"});
 await wait(250);
 log("bottom",window.scrollY,rows.querySelector(".lib-row:last-child")?.dataset.id,[...rows.querySelectorAll(".lib-row")].at(-1)?.dataset.id);
 window.scrollTo(0,0);
 switchView("search");
 state.order=[];state.search.keyword="海边";state.search.done=true;
 let search=[];
 for (let n=0;n<11;n++){
  await next();t=performance.now();
  for(const d of data.slice(n*12,n*12+12)){state.results.set(d.uid,d);state.order.push(d.uid)}
  sortResults();renderResults();void byId("results").offsetHeight;search.push(performance.now()-t);
 }
 log('search',search,state.order.length,document.querySelectorAll(".track-row").length);
 await next();
 byId("selectAll").click();
 log("selection",state.selected.size);
 byId("clearSelection").click();
 log("cleared",state.selected.size);
 const file=i=>({id:'task'+i,track:data[i],bytes_total:500000,bytes_done:0,status:'queued',status_text:'排队中'});
 state.queue.active=Array.from({length:99},(_,i)=>file(i));
 openQueue();applyJob(file(99));
 let tt=performance.now();
 for(let i=0;i<50;i++)applyJob({...file(99),status:"downloading",status_text:"下载中",percent:i,bytes_done:5000*i,speed:39000});
 const ms=(performance.now()-tt)/50;
 log("queue",ms,byId('queueActive').children.length,byId('queueActive').querySelector('.q-meta span').textContent);
 applyJob({...file(99),status:'done',status_text:'已完成',bytes_done:500000,quality_label:'无损'});
 log('queueEnd',byId('queueActive').children.length,byId('queueRecent').children.length,byId('queueCount').textContent);
 closeQueue();

 switchView("now");
 await wait(300);log("done",errors,document.hidden);
})().catch(e=>log("exception",String(e),e.stack?.slice(0,170)));
})();

// From the original MOSS Voice Design Metal backdrop and orb, adapted for WebGL.
const liquidFragment = `
precision highp float;
uniform vec2 res;
uniform vec3 focus;
uniform float tick,energy,bass,artOpacity;
uniform sampler2D artwork;
float hash(vec2 p){vec3 a=fract(p.xyx*vec3(.1031,.1030,.0973));a+=dot(a,a.yzx+33.33);return fract((a.x+a.y)*a.z);}
float noise(vec2 p){vec2 i=floor(p),b=fract(p);b=b*b*(3.-2.*b);return mix(mix(hash(i),hash(i+vec2(1,0)),b.x),mix(hash(i+vec2(0,1)),hash(i+1.),b.x),b.y);}
float gauss(float x){return exp(-x*x);}
vec3 tint(float a){return mix(vec3(.43,.74,1.),vec3(1.,.72,.39),a);}
vec3 orb(vec2 w,float t,float e,float g,out float alpha){
 float a=atan(w.y,w.x),r=length(w);
 vec2 sd=vec2(cos(a),sin(a));
 float bend=.039*sin(3.*a+t*1.13)+.022*sin(4.*a-t*.96)+.018*cos(2.*a+t*.67)+.010*sin(6.*a+t*.73);
 bend+=e*(.042*sin(5.*a+t*2.57)+.023*cos(7.*a-t*1.65)+.016*sin(10.*a+t*2.18));
 float rr=r/(1.+bend);
 vec2 p=w+.10*vec2(cos(t*.71),sin(t*.97));
 float n=noise(p*2.+vec2(t*.42,-t*.29))*.69+noise(p*4.+vec2(-t*.31,t*.26))*.31;
 float f=mix(length(p),rr,smoothstep(.44,1.,rr))+.15*(n-.5)+.022*sin(p.x*5.+p.y*4.+t*1.3);
 f+=.011*g;
 vec3 gold=mix(vec3(.78,.48,.29),vec3(.91,.68,.50),n);
 vec3 ice=vec3(.62,.77,.98);
 vec3 col=mix(gold,vec3(1.,.924,.685),smoothstep(.015,.49,f+.075*sin(t*.83+3.*p.x)));
 col=mix(col,vec3(.81,.903,.965),smoothstep(.36,.62,f));
 col=mix(col,ice,smoothstep(.53,.685,f));
 col=mix(col,vec3(.16,.19,.338),smoothstep(.62,.866,f));
 col=mix(col,vec3(.25,.158,.15),smoothstep(.79,.906,f));
 col=mix(col,vec3(1.,.749,.466),smoothstep(.867,.977,rr+.023*(n-.5)));
 col=mix(col,vec3(.97,.967,1.),smoothstep(.949,1.003,rr));
 col+=.17*gauss((rr-.969)*41.)*max(0.,sin(3.*a+t));
 col+=.135*gauss((f-.54)*7.)*n;
 col+=.088*gauss((rr-.712)*15.)*(.5+.5*sin(t+2.*a));
 col+=.28*gauss(length((p+vec2(.49,.23))*vec2(1.2,.92))*6.);
 col+=.15*gauss((length(p+vec2(.49,.23))-.129)*51.)*gauss((p.y+.34)*15.);
 col+=.15*gauss((rr-1.022)*74.)*(.5+.5*sin(2.*a-t));
 // The central image stays steady. The rim shares the shape, refraction and
 // edge lighting of the liquid surface rather than moving the entire sleeve.
 if (artOpacity>0. && rr<1.02) {
   float edge=smoothstep(.38,.98,rr);
   float lens=mix(r,rr,edge);
   vec2 uv=.5 + sd*lens*(.49+.093*lens*lens);
   vec2 tangent=vec2(-sd.y,sd.x);
   uv+=edge*(tangent*.014*sin(4.*a+t*.91)+sd*(n-.5)*.032);
   // Progressively soften the periphery without repeating sharp edges or type.
   vec3 printColor=texture2D(artwork,uv,edge*edge*4.5).rgb;
   // A cool meniscus draws the sleeve into the warm outer contour.
   float depth=rr+.06*(n-.5)*edge+.012*sin(4.*a-t)*edge;
   float fade=smoothstep(.59,.923,depth);
   vec3 light=mix(vec3(.54,.76,1.),vec3(1.,.83,.63),.46+.42*cos(a-t*.58));
   vec3 glassColor=printColor*(1.-.23*edge);
   glassColor+=light*gauss((depth-.742)*10.)*(.19+.13*cos(a*2.+t*.59));
   glassColor+=vec3(.81,.91,1.)*.14*gauss((depth-.82)*19.);
   glassColor+=.19*gauss(length((w+vec2(.41,.48))*vec2(.65,1.45))*4.);
   glassColor+=.102*gauss((length(w+vec2(.06,.05))-.74)*37.)*pow(max(0.,cos(a+2.25)),16.);
   col=mix(col,glassColor,artOpacity*(1.-fade));
 }
 col+=g*vec3(.033,.031,.034);
 float mask=1.-smoothstep(.976,1.048,rr);
 float haze=.19*gauss((rr-.99)*6.)+.065*gauss((rr-1.)*2.4);
 alpha=mask+(1.-mask)*haze;
 return mix(vec3(.58,.66,.87),col,mask/max(.0001,alpha));
}

void main(){
 vec2 uv=vec2(gl_FragCoord.x/res.x,1.-gl_FragCoord.y/res.y);
 vec2 plane=vec2(1080.*res.x/res.y,1080.);
 vec2 p=uv*plane;
 float t=tick,e=energy,b=bass;
 vec2 ctr=focus.xy*plane;
 float radius=focus.z*1080.;
 float grain=hash(gl_FragCoord.xy+floor(t*18.)*.674)-.5;
 // Slowly rolling, refractive companion lenses. Preserve the halftone pitch outside each silhouette.
 vec2 warped=p;vec3 glass=vec3(0.);float soft=0.;
 for(int i=0;i<2;i++){
  float h=float(i),dir=1.-2.*h;
  float vtime=t*(.59-.14*h)+h*2.94;
  vec2 center=vec2(110.+(plane.x-220.)*h+dir*(121.*sin(vtime)+45.*sin(t*.988+h)),820.-580.*h+109.*cos(.78*vtime)+35.*sin(t*.97+h));
  float size=min(1.,plane.x/1300.)*(121.-37.*h)*(1.+.17*sin(.71*t+4.*h)+.08*e+.026*b);
  vec2 pos=(p-center)/size;
  if(abs(pos.x)<1.6&&abs(pos.y)<1.6){
   float rad=length(pos),theta=atan(pos.y,pos.x);
   float k=rad*(1.+.048*sin(3.*theta+vtime*1.94)+.033*cos(5.*theta-vtime)+.029*e*sin(6.*theta+t*2.4));
   float mask=1.-smoothstep(.88,1.07,k);
   float front=.55+.45*cos(.94*t+h*2.);
   float fade=(.72+.28*front)*(1.-.61*smoothstep(.958,.99,1.-abs((p.y-955.)/1300.)))*(.57+.43*smoothstep(550.,780.,abs(p.x-960.)));
   vec2 n=pos/max(.001,rad);
   warped-=pos*size*mask*(.30+.14*sin(k*5.+vtime));
   warped+=vec2(n.y,-n.x)*mask*rad*4.2*sin(vtime);
   float rim=gauss((k-.956)*19.),curve=gauss((k-.867)*26.);
   float glint=pow(max(0.,cos(theta+vtime*1.45)),7.);
   float cold=.52+.46*cos(theta-vtime);
   float glow=gauss((k-1.)*5.);
   float val=.056*mask+.05*glow+.08*rim+.32*glint*rim+.09*curve*(1.-cold)+.088*gauss(length((pos+vec2(.37,.52))*vec2(.85,1.))*4.);
   glass+=val*fade*(.8+.2*front)*tint(cold);
   soft+=mask*.28;
  }
 }
 float pitch=mix(6.,10.,smoothstep(500.,1900.,plane.x));
 vec2 g=warped/pitch;vec2 pt=(floor(g)+.5)*pitch;vec2 a=(pt-ctr);float r=length(a);
 vec2 grid=abs(fract(g)-.5);
 vec2 xy=(pt-960.)/360.;
 float d=sin(xy.y*1.7+xy.x*1.1+t*.77+sin(xy.x*1.6-t*.51)*1.43);
 float drift=.36+.26*d+.22*cos(1.8*xy.x-t*.71+xy.y+sin(t*.29+xy.y*1.7))+.19*cos(3.1*xy.y+xy.x*1.4+t*.62);
 float pulse=gauss((r-radius-25.-75.*e)/90.);
 float echo=.5+.5*cos(.030*r-t*4.3+1.3*sin(.012*a.y+t));
 float density=clamp(drift+(.18+.33*e)*echo+.22*pulse,0.,1.);
 float size=.038+.382*pow(density,1.5);
 vec2 ds=max(grid-size*.48,vec2(0.));
 float dotmask=1.-smoothstep(size*.52-.045,size*.52+.045,length(ds));
 float edge=clamp(pow(2.*length((uv-.5)*vec2(1.1,1.1)),1.8),0.,1.);
 vec3 col=vec3(.016,.018,.023)+.018*drift;
 vec3 dt=mix(vec3(.73,.74,.78),tint(.5+.5*sin(t*.5+xy.x)),.34+.27*echo);
 col+=dt*.83*dotmask*(.048+.127*density+.045*e*echo)*(.32+.68*edge)*density;
 col+=vec3(.23,.34,.5)*.064*gauss((p.x-1400.-360.*sin(t*.4))/540.)*gauss((p.y-800.)/310.);
 col+=vec3(.7,.47,.3)*.045*gauss((p.x-260.-230.*sin(t*.37))/500.)*gauss(p.y/240.);
 col=col*(1.+soft)+glass;

 vec2 rel=(uv-focus.xy)*res/res.y;
 if(focus.z>0. && length(rel)<2.1*focus.z){
   float alpha;
   vec3 color=orb(rel/focus.z,t,e,grain,alpha);
   col=mix(col,color,alpha);
 }
 // Broader pools of light refract through the controls and the search surface.
 float a1=gauss(length((uv-vec2(.26+.08*sin(t*.32),1.14))*vec2(3.7,6.)));
 float a2=gauss(length((uv-vec2(.74+.13*cos(t*.42),1.14))*vec2(4.8,5.8)));
 col+=vec3(.94,.57,.33)*a1*.48+vec3(.43,.71,1.)*a2*.56;
 if(focus.z==0.){
   float y=uv.y-.45+.17*sin(4.5*uv.x+t*.24);
   float glow=gauss(y*4.)+.64*gauss((y-.12)*10.);
   col+=tint(uv.x)*glow*(.095+.075*drift);
 }
 gl_FragColor=vec4(col+.013*grain+.010*(hash(floor(gl_FragCoord.xy*.55))-.5),1.);
}
`;

let uploadCover = null;

// The media element still plays normally on browsers without Web Audio or WebGL.
function initAmbient() {
  const canvas = $("#ambient");
  const gl = canvas.getContext("webgl", { alpha: false, antialias: false, depth: false });
  if (!gl) return;
  const program = gl.createProgram();
  function compile(type, code) {
    const shader = gl.createShader(type);
    gl.shaderSource(shader, code);
    gl.compileShader(shader);
    if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
      throw new Error(gl.getShaderInfoLog(shader));
    }
    gl.attachShader(program, shader);
    gl.deleteShader(shader);
  }
  try {
    compile(gl.VERTEX_SHADER, "attribute vec2 p; void main(){gl_Position=vec4(p,0.,1.);}");
    compile(gl.FRAGMENT_SHADER, liquidFragment);
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(program));
  } catch (error) { console.warn(error); return; }
  gl.useProgram(program);
  const loc = name => gl.getUniformLocation(program, name);
  const [res, focus, tick, energy, bass] = ["res","focus","tick","energy","bass"].map(loc);
  gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1,3,-1,-1,3]), gl.STATIC_DRAW);
  const pos = gl.getAttribLocation(program, "p");
  gl.enableVertexAttribArray(pos);
  gl.vertexAttribPointer(pos, 2, gl.FLOAT, false, 0, 0);
  const texture = gl.createTexture();
  const opacity = loc("artOpacity");
  gl.activeTexture(gl.TEXTURE0);
  gl.bindTexture(gl.TEXTURE_2D, texture);
  gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR);
  gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,1,1,0,gl.RGBA,gl.UNSIGNED_BYTE,new Uint8Array([0,0,0,0]));
  gl.uniform1i(loc("artwork"),0);
  let artStart = null;
  uploadCover = image => {
    artStart = null;
    schedule();
    if (!image) {
      gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR);
      gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,1,1,0,gl.RGBA,gl.UNSIGNED_BYTE,null);
      return false;
    }
    const url = new URL(image.src,location.href);
    if (url.origin !== location.origin && url.protocol !== "data:") return false;
    const surface = document.createElement("canvas");
    try {
      // Rasterize once per track, including SVGs and nonsquare embedded covers.
      const size = Math.min(image.naturalWidth,image.naturalHeight);
      surface.width = surface.height = Math.min(1024,2 ** Math.ceil(Math.log2(size)));
      const pen = surface.getContext("2d");
      pen.drawImage(image,(image.naturalWidth-size)/2,(image.naturalHeight-size)/2,
                    size,size,0,0,surface.width,surface.height);
      gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,surface);
      gl.generateMipmap(gl.TEXTURE_2D);
      gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR_MIPMAP_LINEAR);
      artStart = performance.now();
      return true;
    } catch { return false; }
    finally { surface.width = surface.height = 0; }
  };
  const motion = matchMedia("(prefers-reduced-motion: reduce)");
  const audio = $("#audio");
  const orb = $("#orb");
  let analyser, context, bins, start = 0, t = 1.1, e = 0, low = 0;
  audio.addEventListener("play", () => {
    try {
      if (!context && window.AudioContext) {
        context = new AudioContext();
        analyser = context.createAnalyser();
        analyser.fftSize = 512;
        analyser.smoothingTimeConstant = .72;
        bins = new Uint8Array(analyser.frequencyBinCount);
        const source = context.createMediaElementSource(audio);
        source.connect(context.destination);
        source.connect(analyser);
      }
      context?.resume().catch(() => {});
    } catch (error) { console.warn(error); }
  });
  // 几何只随布局改变。频谱渲染不再在每一帧同步读取页面尺寸。
  let raf = 0, geometry;
  function resize() {
    geometry = null;
    schedule();
  }
  function measure() {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    if (!h || !w) return null;
    const rect = orb.getBoundingClientRect();
    const scale = Math.min(devicePixelRatio, 1.65, Math.sqrt(2500000 / (w * h)));
    const width = Math.round(w * scale), height = Math.round(h * scale);
    if (canvas.width !== width || canvas.height !== height) {
      canvas.width = width;
      canvas.height = height;
      gl.viewport(0, 0, width, height);
    }
    gl.uniform2f(res, width, height);
    return {x:(rect.left+rect.width/2)/w, y:(rect.top+rect.height/2)/h, radius:rect.width/h};
  }
  function schedule() {
    if (!raf && !document.hidden && !gl.isContextLost()) raf = requestAnimationFrame(frame);
  }
  function frame(now) {
    raf = 0;
    if (document.hidden || gl.isContextLost()) return;
    const dt = now - start;
    if (!motion.matches) schedule();
    // 播放时与显示器同步。暂停后保留缓慢流动，降低静置时的耗电。
    if (!motion.matches && audio.paused && dt < 31) return;
    start = now;
    geometry ??= measure();
    if (!geometry) return;
    if (!motion.matches) {
      t += Math.min(dt, 100) * (audio.paused ? .00032 : .00092);
      let level = 0, kick = 0;
      if (analyser && !audio.paused) {
        analyser.getByteFrequencyData(bins);
        for (let i=1; i<65; i++) level += bins[i] / (64*180);
        kick = (bins[1]+bins[2]+bins[3])/765;
      }
      // 平滑系数按实际帧间隔换算，刷新率变化时不改变音乐律动速度。
      const step = Math.min(dt, 100) * .03;
      e += (Math.min(level,1) - e) * (1 - .70 ** step);
      low += (kick - low) * (1 - .67 ** step);
    }
    gl.uniform3f(focus, geometry.x, geometry.y, geometry.radius * (.482 + .031 * low));
    const mix = artStart === null ? 0 : motion.matches ? 1 : Math.min(1,Math.max(0,(now-artStart)/480));
    gl.uniform1f(opacity, mix * mix * (3 - 2 * mix));
    gl.uniform1f(tick, t);
    gl.uniform1f(energy, e);
    gl.uniform1f(bass, low);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
    if (!document.documentElement.classList.contains("webgl")) document.documentElement.classList.add("webgl");
  }
  canvas.addEventListener("webglcontextlost", () => document.documentElement.classList.remove("webgl"));
  const observer = new ResizeObserver(resize);
  observer.observe(orb);
  observer.observe(canvas);
  motion.addEventListener("change", schedule);
  window.addEventListener("resize", resize);
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) {
      cancelAnimationFrame(raf);
      raf = 0;
      canvas.width = canvas.height = 1;
    } else resize();
  });
  schedule();
}

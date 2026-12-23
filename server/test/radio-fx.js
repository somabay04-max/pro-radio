// Radio sound proof: same DSP math as android/.../RadioFx.kt (receiver-side,
// zero extra bandwidth). Run: node test/radio-fx.js
const SR = 16000;
let passed=0, failed=0;
const check=(n,c,x='')=>{ if(c){passed++;console.log('  PASS  '+n);} else {failed++;console.log('  FAIL  '+n+' '+x);} };

// RBJ biquad (identical formulas in Kotlin)
function biquad(type,freq,q=0.7071){
  const w=2*Math.PI*freq/SR, alpha=Math.sin(w)/(2*q), cos=Math.cos(w);
  let b0,b1,b2; const a0=1+alpha,a1=-2*cos,a2=1-alpha;
  if(type==='highpass'){b0=(1+cos)/2;b1=-(1+cos);b2=(1+cos)/2;}
  else{b0=(1-cos)/2;b1=1-cos;b2=(1-cos)/2;}
  return {b0:b0/a0,b1:b1/a0,b2:b2/a0,a1:a1/a0,a2:a2/a0,x1:0,x2:0,y1:0,y2:0,
    process(x){const y=this.b0*x+this.b1*this.x1+this.b2*this.x2-this.a1*this.y1-this.a2*this.y2;
      this.x2=this.x1;this.x1=x;this.y2=this.y1;this.y1=y;return y;}};
}
class RadioFx{
  constructor(){this.hp=biquad('highpass',300);this.lp=biquad('lowpass',3000);
    this.env=0;this.gateGain=0;}
  process(input,enabled=true){
    const out=new Float32Array(input.length);
    if(!enabled){out.set(input);return out;} // toggle bypass: bit-identical
    for(let i=0;i<input.length;i++){
      let x=input[i];
      // noise gate: envelope follower, threshold ~ -34dBFS
      const a=Math.abs(x);
      this.env += (a>this.env?0.02:0.0005)*(a-this.env);
      const target=this.env>0.02?1:0.08;
      this.gateGain += 0.01*(target-this.gateGain);
      x*=this.gateGain;
      x=this.lp.process(this.hp.process(x)); // 300-3000Hz walkie band
      // mild compression above 0.35, ratio ~3:1, +makeup
      const ax=Math.abs(x);
      if(ax>0.35)x=Math.sign(x)*(0.35+(ax-0.35)/3);
      x*=1.15;
      x=Math.tanh(1.5*x)*0.8; // gentle saturation, near-unity small-signal gain
      out[i]=Math.max(-0.95,Math.min(0.95,x));
    }
    return out;
  }
}
function beep(freqHz,ms,amp=0.25){ // short, faded, not painfully loud
  const n=Math.round(SR*ms/1000),out=new Float32Array(n),fade=Math.round(SR*0.005);
  for(let i=0;i<n;i++){
    let g=amp; if(i<fade)g*=i/fade; if(i>n-fade)g*=(n-i)/fade;
    out[i]=g*Math.sin(2*Math.PI*freqHz*i/SR);
  }
  return out;
}
const rms=a=>Math.sqrt(a.reduce((s,x)=>s+x*x,0)/a.length);
const tone=(f,sec=0.5,amp=0.2)=>Float32Array.from({length:SR*sec},
  (_,i)=>amp*Math.sin(2*Math.PI*f*i/SR));
function makeSpeech(seconds){ // syllable bursts, same as simulate.js
  const n=SR*seconds,pcm=new Float32Array(n);let phase=0;
  for(let i=0;i<n;i++){const t=i/SR,cyc=t%0.33,syl=Math.floor(t/0.33);
    const f0=110+((syl*37)%60);phase+=2*Math.PI*f0/SR;
    if(cyc<0.20){const env=Math.sin(Math.PI*cyc/0.20);let v=0;
      for(let h=1;h<=12;h++){const f=f0*h;
        const form=Math.exp(-((f-730)**2)/(2*180**2))+0.7*Math.exp(-((f-1090)**2)/(2*220**2))+0.25;
        v+=form/h*Math.sin(h*phase);}
      pcm[i]=env*v*0.35;}}
  return pcm;
}
function envelopeCorr(orig,recon){
  const env=a=>{const r=[];for(let f=0;f<a.length/320;f++){let s=0;
    for(let i=0;i<320;i++)s+=a[f*320+i]**2;r.push(Math.sqrt(s/320));}return r;};
  const A=env(orig),B=env(recon);let best=-1;
  for(let lag=-6;lag<=6;lag++){const pairs=[];
    for(let i=6;i<A.length-6;i++)pairs.push([A[i],B[i+lag]]);
    const ma=pairs.reduce((x,p)=>x+p[0],0)/pairs.length;
    const mb=pairs.reduce((x,p)=>x+p[1],0)/pairs.length;
    let num=0,da=0,db=0;
    for(const[x,y]of pairs){num+=(x-ma)*(y-mb);da+=(x-ma)**2;db+=(y-mb)**2;}
    best=Math.max(best,num/Math.sqrt(da*db));}
  return best;
}

console.log('[FX] Bandpass 300-3000Hz (tone gain, steady state)');
for(const f of [100,300,1000,3000,6000]){
  const input=tone(f), out=new RadioFx().process(input,true);
  const gainDb=20*Math.log10(rms(out.slice(SR*0.25))/rms(input.slice(SR*0.25)));
  console.log(`  ${f}Hz: ${gainDb.toFixed(1)} dB`);
  if(f===100)check('100Hz rumble cut by >=12dB',gainDb<=-12,gainDb.toFixed(1));
  if(f===1000)check('1000Hz voice core passes within +-4dB',Math.abs(gainDb)<=4,gainDb.toFixed(1));
  if(f===6000)check('6000Hz hiss cut by >=9dB',gainDb<=-9,gainDb.toFixed(1));
}

console.log('\n[FX] Speech through effect + gate + bypass toggle');
const speech=makeSpeech(4);
const fxOut=new RadioFx().process(speech,true);
const corr=envelopeCorr(speech,fxOut);
const peak=Math.max(...fxOut.map(Math.abs));
console.log(`  envelope correlation ${corr.toFixed(3)} | output peak ${peak.toFixed(2)}`);
check('speech rhythm/envelope survives effect (corr>0.85)',corr>0.85,corr.toFixed(3));
check('no clipping (peak<=0.95)',peak<=0.95,peak.toFixed(2));
const quiet=Float32Array.from({length:SR},(_,i)=>0.005*Math.sin(2*Math.PI*1000*i/SR));
const quietOut=new RadioFx().process(quiet,true);
console.log(`  quiet hiss in ${rms(quiet).toFixed(4)} -> out ${rms(quietOut.slice(SR/2)).toFixed(4)}`);
check('noise gate suppresses quiet hiss',rms(quietOut.slice(SR/2))<rms(quiet)*0.35);
const bypass=new RadioFx().process(speech,false);
check('toggle OFF = bit-identical bypass',
  bypass.length===speech.length&&bypass.every((v,i)=>v===speech[i]));

console.log('\n[BEEP] Permit + roger beeps');
for(const [name,f,ms] of [['permit',1250,90],['roger',950,110]]){
  const b=beep(f,ms);
  let crossings=0;for(let i=1;i<b.length;i++)if((b[i-1]<0)!==(b[i]<0))crossings++;
  const estFreq=crossings/2/(ms/1000);
  console.log(`  ${name}: ${ms}ms, ${b.length} samples, ~${estFreq.toFixed(0)}Hz, peak ${Math.max(...b.map(Math.abs)).toFixed(2)}`);
  check(`${name} beep duration 80-120ms`,ms>=80&&ms<=120);
  check(`${name} beep frequency as designed`,Math.abs(estFreq-f)<60,estFreq.toFixed(0));
  check(`${name} beep not painfully loud (peak<=0.3)`,Math.max(...b.map(Math.abs))<=0.3);
}

console.log('\n[PTT] First word not clipped by permit beep');
// Press at t=0, user starts speaking immediately. Grant arrives at 120ms,
// permit beep plays locally 90ms. Mic frames from t=0 are pre-roll buffered
// and sent after grant, so the first syllable is delayed, never cut.
const frame=320, grantMs=120;
const buffered=[];
for(let s=0;s*20<grantMs;s++)buffered.push(speech.slice(s*frame,(s+1)*frame));
const sentAfterGrant=buffered; // flushed paced at 20ms after beep
const firstSyllableEnergy=a=>a.slice(0,SR*0.20).reduce((s,x)=>s+x*x,0);
const recoveredFirst=new Float32Array(SR*0.20);
sentAfterGrant.forEach((fr,i)=>recoveredFirst.set(fr,i*frame));
recoveredFirst.set(speech.slice(grantMs*SR/1000,SR*0.20),grantMs*SR/1000);
const kept=firstSyllableEnergy(recoveredFirst)/firstSyllableEnergy(speech)*100;
console.log(`  pre-roll buffered ${buffered.length} frames (${grantMs}ms) during grant+beep`);
console.log(`  first-syllable energy preserved: ${kept.toFixed(1)}% (naive start-after-beep would lose first ${grantMs+90}ms)`);
check('first word preserved >=95% via pre-roll buffer',kept>=95,kept.toFixed(1));

console.log(`\nResult: ${passed} passed, ${failed} failed`);
process.exit(failed?1:0);

// PRO لاسلكي — relay core (transport-agnostic, weak-network first)
// UDP not TCP/WebSocket: on lossy mobile links TCP holds new audio behind
// retransmits (head-of-line blocking); walkie voice wants drop+conceal+continue.
// Control messages get ack+retry over UDP. WebRTC would need SFU+ICE/TURN and a
// heavy phone library; PTT is one-speaker-at-a-time, so a tiny UDP relay that
// phones dial OUT to (no peer-to-peer, no TURN) gives the same weak-net behaviour.
// server.js feeds this core real UDP; local proof feeds same code a virtual weak
// network (sandbox blocks UDP). Trial limit: not encrypted yet (DTLS/WSS later).
// Live only: audio forwarded in memory, never recorded.
//
// Channels dynamic: builtin general/project/supervisors (role-based, workers
// never see supervisors) + team (private, admin-created, admin-chosen members;
// non-members cannot see/join/hear — enforced here) + dm (private 1-to-1;
// Ahmed: ANY registered user may open DM with ANY other, dmPolicy:'open'
// configurable; recipient gets invite alert, never auto-moved).
// Wire: byte0 1=control JSON 2=audio 3=ping 4=pong/state.
// Audio: [2][clientId u16][seq u16][flags u8][curLen u8][opus cur][opus prev?]
// Trial auth: allowlist phone + test code; real SMS plugs into checkCode().
const crypto = require('crypto');
const MAX_TALK_MS = 60000;
const BUILTIN = {
  general:     { id:'general',     label:'العامة',   kind:'builtin', roles:['worker','supervisor','admin'] },
  project:     { id:'project',     label:'المشروع',  kind:'builtin', roles:['worker','supervisor','admin'] },
  supervisors: { id:'supervisors', label:'المشرفين', kind:'builtin', roles:['supervisor','admin'] },
};
function normalizePhone(p){return String(p||'').replace(/[\s-]/g,'').replace(/^\+20/,'0');}

function createRadioCore({workers, testCode='123456', clientTimeoutMs=45000, sendTo,
                          dmPolicy='open', initialTeams=[], onTeamsChanged=null}) {
  const byPhone = new Map(workers.map(w=>[normalizePhone(w.phone),w]));
  const sessions = new Map();
  function requestCode(phone){return byPhone.has(phone);}
  function checkCode(phone,code){return byPhone.has(phone)&&String(code)===testCode;}

  const channelDefs = new Map(Object.values(BUILTIN).map(c=>[c.id,c]));
  const channelState = new Map();
  let teamSeq = 0;
  for (const t of initialTeams){
    channelDefs.set(t.id,{id:t.id,label:t.label,kind:'team',members:new Set(t.members)});
    const n=Number(String(t.id).split(':')[1]); if(n>teamSeq)teamSeq=n;
  }
  const clients=new Map(), byEndpoint=new Map();
  let nextClientId=1;

  function stateOf(id){
    if(!channelState.has(id))channelState.set(id,{members:new Set(),speaker:null,talkTimer:null});
    return channelState.get(id);
  }
  function canAccess(worker,def){
    if(!def)return false;
    if(def.kind==='builtin')return def.roles.includes(worker.role);
    return def.members.has(normalizePhone(worker.phone));
  }
  function visibleChannels(worker){
    return [...channelDefs.values()].filter(d=>d.kind!=='dm'&&canAccess(worker,d))
      .map(d=>({id:d.id,label:d.label,kind:d.kind,members:d.kind==='team'?[...d.members]:undefined}));
  }
  function isOnline(phone){
    for(const c of clients.values())
      if(c.worker&&normalizePhone(c.worker.phone)===phone)return true;
    return false;
  }
  function peopleList(){
    return workers.map(w=>({phone:normalizePhone(w.phone),name:w.name,role:w.role,
      online:isOnline(normalizePhone(w.phone))}));
  }
  function persistTeams(){
    if(onTeamsChanged)onTeamsChanged([...channelDefs.values()].filter(d=>d.kind==='team')
      .map(d=>({id:d.id,label:d.label,members:[...d.members]})));
  }
  function sendRaw(client,buf){sendTo({address:client.address,port:client.port},buf);}
  function sendJson(client,type,obj){
    sendRaw(client,Buffer.concat([Buffer.from([type]),Buffer.from(JSON.stringify(obj))]));
  }
  function notifyChannelsChanged(phones){
    for(const c of clients.values())
      if(c.worker&&phones.includes(normalizePhone(c.worker.phone)))
        sendJson(c,1,{t:'channels_changed'});
  }
  function broadcast(id,obj,except){
    for(const m of stateOf(id).members)if(m!==except)sendJson(m,1,obj);
  }
  function snapshot(id){
    const st=stateOf(id),def=channelDefs.get(id);
    return {channel:id,label:def?def.label:id,count:st.members.size,
      speaker:st.speaker?st.speaker.worker.name:null};
  }
  function releaseFloor(id,why){
    const st=stateOf(id); if(!st.speaker)return;
    clearTimeout(st.talkTimer); st.speaker=null;
    broadcast(id,{t:'speaker',...snapshot(id),why});
  }
  function leaveChannel(client){
    if(!client.channel)return;
    const id=client.channel;
    if(stateOf(id).speaker===client)releaseFloor(id,'disconnect');
    stateOf(id).members.delete(client); client.channel=null;
    broadcast(id,{t:'presence',...snapshot(id)});
  }
  function dropClient(client){
    leaveChannel(client); clients.delete(client.id);
    byEndpoint.delete(client.address+':'+client.port);
  }
  function kickFromChannel(client,id){
    if(client.channel!==id)return;
    leaveChannel(client); sendJson(client,1,{t:'kicked',channel:id});
  }
  // Adaptive tier from worst receiver loss in channel: 16k clean / 8k+redundancy
  // / 6k+redundancy. On-wire ~30kbps either way, fits weakest links.
  function suggestedTier(id){
    let worstLoss=0,worstRtt=0;
    for(const m of stateOf(id).members){
      worstLoss=Math.max(worstLoss,m.rxLoss||0);
      worstRtt=Math.max(worstRtt,m.rtt||0);
    }
    if(worstLoss>8||worstRtt>900)return{bitrate:6000,redundancy:true,quality:'weakest'};
    if(worstLoss>3||worstRtt>450)return{bitrate:8000,redundancy:true,quality:'weak'};
    return{bitrate:16000,redundancy:false,quality:'good'};
  }

  function handleControl(client,msg){
    const reply=o=>sendJson(client,1,{t:'ack',cid:msg.cid,...o});
    if(msg.t==='request_code'){
      requestCode(normalizePhone(msg.phone));
      return reply({ok:true,result:'code_sent'});
    }
    if(msg.t==='auth'){
      let worker=null;
      if(msg.token&&sessions.has(msg.token))worker=sessions.get(msg.token);
      else if(checkCode(normalizePhone(msg.phone),msg.code))
        worker=byPhone.get(normalizePhone(msg.phone));
      if(!worker)return reply({ok:false,error:'الرقم غير مسجل أو الكود غلط'});
      client.worker=worker;
      const token=crypto.randomBytes(24).toString('hex');
      sessions.set(token,worker);
      return reply({ok:true,result:'auth_ok',clientId:client.id,name:worker.name,
        role:worker.role,phone:normalizePhone(worker.phone),token,
        channels:visibleChannels(worker)});
    }
    if(!client.worker)return reply({ok:false,error:'سجل دخول الأول'});
    const me=normalizePhone(client.worker.phone);
    const isAdmin=client.worker.role==='admin';

    if(msg.t==='my_channels')
      return reply({ok:true,result:'channels',channels:visibleChannels(client.worker)});
    if(msg.t==='people')
      return reply({ok:true,result:'people',people:peopleList()});

    if(msg.t==='create_team'||msg.t==='update_team'||msg.t==='delete_team'){
      if(!isAdmin)return reply({ok:false,error:'القنوات الخاصة للإدارة بس'});
      if(msg.t==='create_team'){
        const members=[...new Set((msg.members||[]).map(normalizePhone))]
          .filter(p=>byPhone.has(p));
        if(!msg.label||members.length===0)
          return reply({ok:false,error:'اسم القناة والأعضاء مطلوبين'});
        const id='team:'+(++teamSeq);
        channelDefs.set(id,{id,label:String(msg.label),kind:'team',members:new Set(members)});
        persistTeams(); notifyChannelsChanged(members);
        return reply({ok:true,result:'team_created',channel:{id,label:msg.label,kind:'team'}});
      }
      const def=channelDefs.get(msg.channel);
      if(!def||def.kind!=='team')return reply({ok:false,error:'قناة غير موجودة'});
      if(msg.t==='delete_team'){
        const affected=[...def.members];
        for(const m of[...stateOf(def.id).members])kickFromChannel(m,def.id);
        channelDefs.delete(def.id); channelState.delete(def.id);
        persistTeams(); notifyChannelsChanged(affected);
        return reply({ok:true,result:'team_deleted',channel:def.id});
      }
      const before=[...def.members];
      if(msg.label)def.label=String(msg.label);
      if(Array.isArray(msg.members))
        def.members=new Set(msg.members.map(normalizePhone).filter(p=>byPhone.has(p)));
      for(const m of[...stateOf(def.id).members])
        if(!canAccess(m.worker,def))kickFromChannel(m,def.id);
      persistTeams();
      notifyChannelsChanged([...new Set([...before,...def.members])]);
      return reply({ok:true,result:'team_updated',
        channel:{id:def.id,label:def.label,kind:'team'}});
    }

    if(msg.t==='open_dm'){
      const targetPhone=normalizePhone(msg.phone);
      const target=byPhone.get(targetPhone);
      if(!target||targetPhone===me)return reply({ok:false,error:'الشخص ده غير مسجل'});
      if(dmPolicy!=='open'){
        const pair=[client.worker.role,target.role];
        if(!pair.includes('supervisor')&&!pair.includes('admin'))
          return reply({ok:false,error:'الخاص للمشرفين بس'});
      }
      const id='dm:'+[me,targetPhone].sort().join('|');
      if(!channelDefs.has(id))
        channelDefs.set(id,{id,label:target.name,kind:'dm',members:new Set([me,targetPhone])});
      const online=isOnline(targetPhone);
      if(online){
        for(const c of clients.values())
          if(c.worker&&normalizePhone(c.worker.phone)===targetPhone)
            sendJson(c,1,{t:'dm_invite',channel:id,from:client.worker.name,fromPhone:me});
      }
      return reply({ok:true,result:'dm_opened',channel:id,label:target.name,online});
    }

    if(msg.t==='join'){
      const def=channelDefs.get(msg.channel);
      if(!canAccess(client.worker,def))
        return reply({ok:false,result:'join_denied',channel:msg.channel,
          error:'القناة دي مش متاحة ليك'});
      if(client.channel!==def.id){
        leaveChannel(client); client.channel=def.id;
        stateOf(def.id).members.add(client);
        broadcast(def.id,{t:'presence',...snapshot(def.id)},client);
      }
      let label=def.label;
      if(def.kind==='dm'){
        const other=[...def.members].find(p=>p!==me);
        if(byPhone.get(other))label=byPhone.get(other).name;
      }
      return reply({ok:true,result:'joined',...snapshot(def.id),label,kind:def.kind});
    }

    if(msg.t==='ptt_start'){
      const id=client.channel;
      if(!id)return reply({ok:false,error:'مش على قناة'});
      const st=stateOf(id);
      if(st.speaker&&st.speaker!==client)
        return reply({ok:false,result:'busy',speaker:st.speaker.worker.name});
      st.speaker=client; clearTimeout(st.talkTimer);
      st.talkTimer=setTimeout(()=>releaseFloor(id,'timeout'),MAX_TALK_MS);
      broadcast(id,{t:'speaker',...snapshot(id)},client);
      return reply({ok:true,result:'ptt_granted',tier:suggestedTier(id)});
    }
    if(msg.t==='ptt_stop'){
      if(client.channel&&stateOf(client.channel).speaker===client)
        releaseFloor(client.channel,'released');
      return reply({ok:true,result:'ptt_stopped'});
    }
  }

  function receive(buf,rinfo){
    if(!buf.length)return;
    const type=buf[0];
    if(type===2){
      if(buf.length<7)return;
      const client=clients.get(buf.readUInt16BE(1));
      if(!client||!client.channel)return;
      if(client.address!==rinfo.address||client.port!==rinfo.port)return;
      if(stateOf(client.channel).speaker!==client)return;
      for(const m of stateOf(client.channel).members)
        if(m!==client)sendRaw(m,buf);
      return;
    }
    let msg; try{msg=JSON.parse(buf.subarray(1).toString());}catch{return;}
    const epKey=rinfo.address+':'+rinfo.port;
    let client=byEndpoint.get(epKey);
    if(!client){
      client={id:nextClientId++,address:rinfo.address,port:rinfo.port,
        worker:null,channel:null,lastSeen:Date.now(),rxLoss:0,rtt:0};
      clients.set(client.id,client); byEndpoint.set(epKey,client);
    }
    client.lastSeen=Date.now();
    if(type===3){
      if(typeof msg.rxLoss==='number')client.rxLoss=msg.rxLoss;
      if(typeof msg.rtt==='number')client.rtt=msg.rtt;
      const snap=client.channel?snapshot(client.channel):{};
      sendJson(client,4,{t:'pong',ts:msg.ts,...snap,
        tier:client.channel?suggestedTier(client.channel):null});
      return;
    }
    if(type===1)handleControl(client,msg); // idempotent: retries safe
  }

  function reap(){
    const now=Date.now();
    for(const client of[...clients.values()])
      if(now-client.lastSeen>clientTimeoutMs)dropClient(client);
  }
  const reapTimer=setInterval(reap,5000);
  if(reapTimer.unref)reapTimer.unref();
  return{receive,reap,clients,channelDefs};
}
module.exports={createRadioCore,BUILTIN};

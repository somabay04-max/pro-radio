// PRO لاسلكي — UDP adapter (all logic in radio-core.js).
// Run: PORT=8080 TEST_CODE=123456 node server.js
// Needs a host with public IP + this UDP port open; phones dial out to it
// (no peer-to-peer, no TURN). Private team channels persist in teams.json.
const fs = require('fs');
const path = require('path');
const dgram = require('dgram');
const { createRadioCore } = require('./radio-core');

const PORT = process.env.PORT || 8080;
const workers = JSON.parse(fs.readFileSync(path.join(__dirname,'workers.json'),'utf8')).workers;
const teamsPath = path.join(__dirname,'teams.json');
let initialTeams = [];
try { initialTeams = JSON.parse(fs.readFileSync(teamsPath,'utf8')); } catch {}

const sock = dgram.createSocket('udp4');
const core = createRadioCore({
  workers,
  testCode: process.env.TEST_CODE || '123456', // TRIAL ONLY; real SMS later
  clientTimeoutMs: Number(process.env.CLIENT_TIMEOUT_MS || 45000),
  dmPolicy: 'open', // Ahmed: أي حد يكلم أي حد خاص
  initialTeams,
  onTeamsChanged: teams => fs.writeFileSync(teamsPath, JSON.stringify(teams,null,1)),
  sendTo: (ep,buf) => sock.send(buf, ep.port, ep.address, ()=>{}),
});
sock.on('message',(buf,rinfo)=>core.receive(buf,rinfo));
sock.on('error',e=>console.error('UDP error:',e.message));
sock.bind(PORT,()=>console.log(`PRO radio UDP relay on udp://0.0.0.0:${PORT} (live only, test-code auth)`));

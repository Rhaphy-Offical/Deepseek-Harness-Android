function N(e){return new Worker(""+new URL("worker-DT6vRX99.js",import.meta.url).href,{name:e?.name})}function M(e){throw new Error(`web boot: unknown index injection row ${JSON.stringify(e)}`)}async function F(e,t){for(const r of e)switch(r.kind){case"global":globalThis[r.name]=r.value;break;case"script":{const s=document.createElement("script");s.textContent=r.text,(r.placement==="head"?document.head:document.body).append(s);break}case"script-src":await t(r.src);break;case"script-preload":break;case"style":{const s=document.createElement("style");s.textContent=r.text,document.head.append(s);break}case"html":(r.placement==="head"?document.head:document.body).insertAdjacentHTML("beforeend",r.html);break;default:M(r)}}const $="vfs-image.tar.gz",U=new URL("https://preview.invalid/");function W(e){if(e===void 0)return[];if(!Array.isArray(e))throw new Error("preview fixture manifest links must be an array");return e.map(t=>{const r=A(t),s=r?.label,o=r?.href;if(typeof s!="string"||s.length===0||typeof o!="string"||o.length===0||new URL(o,U).origin!==U.origin)throw new Error("preview fixture manifest contains an invalid link");return{label:s,href:o}})}function A(e){return typeof e=="object"&&e!==null&&!Array.isArray(e)?e:void 0}function H(e){const t=A(e);if(t?.version!==1||!Array.isArray(t.fixtures))throw new Error(`preview fixture manifest must use version ${String(1)}`);const r=[],s=new Set;for(const a of t.fixtures){const i=A(a),n=i?.id,l=i?.label,p=i?.description,h=i?.overlays,c=Array.isArray(h)?h.filter(u=>typeof u=="string"&&u.length>0):[];if(typeof n!="string"||!/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/.test(n)||n==="none"||n==="webfs"||typeof l!="string"||l.length===0||typeof p!="string"||p.length===0||!Array.isArray(h)||h.length===0||c.length!==h.length)throw new Error("preview fixture manifest contains an invalid fixture entry");if(s.has(n))throw new Error(`preview fixture manifest repeats id "${n}"`);s.add(n),r.push({id:n,label:l,description:p,overlays:c})}const o=t.defaultFixture;if(o!==null&&(typeof o!="string"||!s.has(o)))throw new Error("preview fixture manifest defaultFixture does not name a fixture");return{version:1,defaultFixture:o,fixtures:r,links:W(t.links)}}const v=new TextEncoder,B=new TextDecoder,b=512;function y(e,t,r,s){e.set(v.encode(s.toString(8).padStart(r-1,"0")),t)}function V(e){if(v.encode(e).length<=100)return{name:e,prefix:""};for(let t=e.length-1;t>0;t-=1){if(e[t]!=="/")continue;const r=e.slice(0,t),s=e.slice(t+1);if(v.encode(s).length<=100&&v.encode(r).length<=155)return{name:s,prefix:r}}throw new Error(`vfs tar: entry name does not fit the ustar name+prefix split: ${e}`)}function I(e){const t=[];for(const[a,i]of Object.entries(e)){const n=a.endsWith("/"),l=n?0:i.length,{name:p,prefix:h}=V(a),c=new Uint8Array(b);c.set(v.encode(p),0),y(c,100,8,n?493:420),y(c,108,8,0),y(c,116,8,0),y(c,124,12,l),y(c,136,12,0),c.fill(32,148,156),c[156]=n?53:48,c.set(v.encode("ustar"),257),c.set(v.encode("00"),263),c.set(v.encode(h),345);let u=0;for(const f of c)u+=f;if(c.set(v.encode(u.toString(8).padStart(6,"0")),148),c[154]=0,c[155]=32,t.push(c),l>0){t.push(i);const f=l%b;f!==0&&t.push(new Uint8Array(b-f))}}t.push(new Uint8Array(b*2));const r=t.reduce((a,i)=>a+i.length,0),s=new Uint8Array(r);let o=0;for(const a of t)s.set(a,o),o+=a.length;return s}function _(e,t,r){let s=t;for(;s<t+r&&e[s]!==0;)s+=1;return B.decode(e.subarray(t,s))}function z(e){const t=_(e,0,100),r=_(e,345,155),s=r===""?t:`${r}/${t}`,o=Number.parseInt(_(e,124,12).trim()||"0",8),a=Number.parseInt(_(e,100,8).trim()||"0",8)&511,i=e[156],n=i===53||s.endsWith("/");if(i!==48&&i!==0&&i!==53)throw new Error(`vfs tar: unsupported entry type ${String.fromCharCode(i??0)} for "${s}"`);return{name:s,size:o,mode:a,directory:n}}function q(e){const t=[];let r=0;for(;r+b<=e.length;){const s=e.subarray(r,r+b);if(s.every(i=>i===0))break;const o=z(s),a=r+b;t.push({...o,bytes:e.subarray(a,a+o.size)}),r=a+Math.ceil(o.size/b)*b}return t}const J=new Map([[".svg","image/svg+xml"],[".png","image/png"],[".webp","image/webp"],[".jpg","image/jpeg"],[".jpeg","image/jpeg"]]);function Y(e){const t=new Map;for(const r of q(e)){const[,s,o]=/^plugins\/((?:@[^/]+\/)?[^/]+)\/assets\/(.+)$/u.exec(r.name)??[];if(s===void 0||o===void 0)continue;const a=`plugins/${s}/assets/${o.split("/").map(n=>encodeURIComponent(n).replace(/[!'()*]/gu,l=>`%${l.charCodeAt(0).toString(16).toUpperCase()}`)).join("/")}`,i=o.slice(o.lastIndexOf(".")).toLowerCase();t.set(a,URL.createObjectURL(new Blob([new Uint8Array(r.bytes)],{type:J.get(i)??""})))}return r=>t.get(r)??r}const G=`
  [data-preview-text-viewer] {
    width: min(960px, calc(100vw - 32px));
    height: min(720px, calc(100dvh - 32px));
    padding: 0;
    box-sizing: border-box;
    border: 1px solid var(--dsw-alias-border-l2, rgb(0 0 0 / 10%));
    border-radius: var(--dsw-radius-lg, 16px);
    color: var(--dsw-alias-label-primary, #0f1115);
    background: var(--dsw-alias-bg-base, #fff);
    font-family: var(--dsw-font-family, inherit);
  }
  [data-preview-text-viewer][open] { display: flex; flex-direction: column; }
  [data-preview-text-viewer]::backdrop { background: rgb(0 0 0 / 32%); }
  [data-preview-text-viewer] header {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 12px 16px;
    border-bottom: 1px solid var(--dsw-alias-border-l1, rgb(0 0 0 / 6%));
  }
  [data-preview-text-viewer] h2 {
    flex: 1;
    min-width: 0;
    margin: 0;
    overflow: hidden;
    font-size: 14px;
    line-height: 22px;
    font-weight: 500;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  [data-preview-text-viewer] button {
    height: 28px;
    padding: 0 12px;
    border: 1px solid var(--dsw-alias-border-l2, rgb(0 0 0 / 10%));
    border-radius: var(--dsw-radius-sm, 8px);
    color: inherit;
    background: transparent;
    font: inherit;
    cursor: pointer;
  }
  [data-preview-text-viewer] pre {
    flex: 1;
    margin: 0;
    padding: 16px;
    overflow: auto;
    background: var(--dsw-alias-markdown-code-block, transparent);
    font: 13px/20px ui-monospace, SFMono-Regular, Menlo, monospace;
    white-space: pre;
  }
`;function K(e,t){let r=document.querySelector("dialog[data-preview-text-viewer]");if(r===null){const o=document.createElement("style");o.textContent=G,document.head.append(o),r=document.createElement("dialog"),r.dataset.previewTextViewer="";const a=document.createElement("header"),i=document.createElement("h2"),n=document.createElement("button");n.type="button",n.textContent="Close";const l=r;n.addEventListener("click",()=>{l.close()}),r.addEventListener("keydown",p=>{p.stopPropagation()}),a.append(i,n),r.append(a,document.createElement("pre")),document.body.append(r)}const s=r.querySelector("h2");s.textContent=e,s.title=e,r.querySelector("pre").textContent=t,r.open||r.showModal()}var T=class extends Error{dshRemoteStreamFailure;constructor(e,t){super(e.message,t),this.name="TunnelLogicalStreamError",this.dshRemoteStreamFailure=e.kind==="remote"?{kind:"remote",code:e.code,details:e.details}:{kind:"carrier"}}},X=class{frames=[];wake;failed=!1;failure;push(e){this.failed||(this.frames.push(e),this.wake?.(),this.wake=void 0)}fail(e){this.failed||(this.failed=!0,this.failure=e,this.frames.length=0,this.wake?.(),this.wake=void 0)}async next(){for(;this.frames.length===0;){if(this.failed)throw this.failure;await new Promise(e=>{this.wake=e})}return this.frames.shift()}};const Q=500,Z=new TextEncoder,S=/\/\/# sourceMappingURL=([^\r\n]+)\s*$/;function ee(e){const t=new FileReader;return new Promise((r,s)=>{t.addEventListener("load",()=>{r(t.result)},{once:!0}),t.addEventListener("error",()=>{s(t.error??new Error("source map encoding failed"))},{once:!0}),t.readAsDataURL(new Blob([e],{type:"application/json;charset=utf-8"}))})}async function te(e,t,r){const s=S.exec(e);if(s?.[1]===void 0)return e;try{const o=await r(new URL(s[1],new URL(t,globalThis.location.origin)));if(!o.ok)return e.replace(S,"");const a=await ee(await o.arrayBuffer());return e.replace(S,`//# sourceMappingURL=${a}`)}catch{return e.replace(S,"")}}function re(e){if(e!=null){if(typeof e=="string")return Z.encode(e).buffer;if(e instanceof Blob||e instanceof ReadableStream||e instanceof ArrayBuffer)return e;if(ArrayBuffer.isView(e))return e.buffer.slice(e.byteOffset,e.byteOffset+e.byteLength);throw new Error(`web-preview tunnel: unsupported request body ${Object.prototype.toString.call(e)}`)}}const se=new Set([101,204,205,304]);var oe=class{worker;localToken;nextId=1;unary=new Map;bodyStreams=new Map;logicalStreams=new Map;inFlight=new Map;releases=new Map;constructor(e){this.worker=e,e.addEventListener("message",t=>{this.receive(t.data)}),e.addEventListener("error",t=>{const r=new Error(`web-preview tunnel: worker failed: ${t.message}`);for(const o of this.inFlight.keys())this.warnRefusal(o,`worker failed: ${t.message}`);this.inFlight.clear();for(const o of this.unary.values())o.reject(r);this.unary.clear();for(const o of this.bodyStreams.values())o.error(r);this.bodyStreams.clear();const s=new T({kind:"carrier",message:`web-preview tunnel: worker failed: ${t.message}`},{cause:r});for(const{inbox:o}of this.logicalStreams.values())o.fail(s);this.logicalStreams.clear();for(const o of this.releases.values())o();this.releases.clear()})}init(e,t=[],r,s){const o=globalThis,a=typeof o.__DSH_LOCAL_TOKEN__=="string"&&o.__DSH_LOCAL_TOKEN__!==""?o.__DSH_LOCAL_TOKEN__:void 0;this.localToken=a;const i={t:"init",image:e,overlays:t,...r===void 0?{}:{vfsSaveUrl:r},...a===void 0?{}:{deviceBridge:!0,localToken:a},...s===void 0?{}:{env:s}};this.worker.postMessage(i)}fetch=async(e,t)=>{const r=t?.signal;if(r?.aborted===!0)throw new DOMException("The operation was aborted.","AbortError");const s=this.nextId++,o=t?.body===void 0||t.body===null?void 0:re(t.body),a={t:"req",id:s,method:t?.method??"GET",url:new URL(e,globalThis.location.origin).toString(),headers:{...this.localToken===void 0?{}:{"x-dsh-local-token":this.localToken},...Object.fromEntries(new Headers(t?.headers).entries())},...o===void 0?{}:{body:o}},i=new Promise((l,p)=>{this.unary.set(s,{resolve:l,reject:p})});if(this.inFlight.set(s,`${a.method} ${a.url}`),o instanceof ReadableStream?this.worker.postMessage(a,[o]):this.worker.postMessage(a),r==null)return await i;const n=this.rejectOnAbort(s,r);try{const l=await Promise.race([i,n.rejected]);return this.bodyStreams.has(s)&&this.observeStreamAbort(s,r),l}finally{n.release()}};async*open(e,t,r,s){r.throwIfAborted();const o=this.nextId++,a=new X,i={inbox:a,pump:void 0};let n=!1,l=!1;const p=()=>{a.fail(r.reason)};r.addEventListener("abort",p,{once:!0}),this.logicalStreams.set(o,i),this.inFlight.set(o,`STREAM ${e}`);try{const h={t:"stream-open",id:o,endpoint:e,payload:t,...this.localToken===void 0?{}:{headers:{"x-dsh-local-token":this.localToken}}};try{this.worker.postMessage(h),n=!0}catch(c){throw new T({kind:"carrier",message:`web-preview tunnel: failed to open Remote stream ${e}`},{cause:c})}for(s!==void 0&&(i.pump=this.pumpUplink(o,s,r,a));;){const c=await a.next();if(r.throwIfAborted(),c.t==="stream-item"){yield c.value;continue}if(l=!0,c.t==="stream-error")throw new T(c.failure);return}}finally{r.removeEventListener("abort",p),this.logicalStreams.delete(o),this.inFlight.delete(o),i.pump?.stop(),n&&!l&&this.abortWorkerOperation(o),i.pump!==void 0&&await i.pump.done}}pumpUplink(e,t,r,s){const o=Promise.withResolvers(),a=t[Symbol.asyncIterator](),i={active:!0,released:!1},n=()=>{i.released||(i.released=!0,Promise.resolve(a.return?.()).catch(()=>{}))};return{done:this.forwardUplink(e,a,o.promise,()=>i.active&&!r.aborted).then(l=>{i.released||=l},l=>{s.fail(l)}).then(n),stop:()=>{i.active=!1,o.resolve({value:void 0,done:!0}),n()}}}async forwardUplink(e,t,r,s){for(;;){const o=await Promise.race([t.next(),r]);if(!s())return!1;if(o.done===!0)break;this.worker.postMessage({t:"stream-uplink-item",id:e,value:o.value})}return this.worker.postMessage({t:"stream-uplink-end",id:e}),!0}async bootPayload(){const e=await this.fetch("/__boot__");if(!e.ok)throw new Error(`web-preview tunnel: boot payload failed with HTTP ${String(e.status)}: ${await e.text()}`);return await e.json()}async packageAssets(){const e=await this.fetch("/__assets__");if(!e.ok)throw new Error(`web-preview tunnel: package assets failed with HTTP ${String(e.status)}: ${await e.text()}`);return Y(new Uint8Array(await e.arrayBuffer()))}async loadBundle(e){const t=await this.fetch(e);if(!t.ok)throw new Error(`web-preview tunnel: bundle ${e} failed with HTTP ${String(t.status)}`);const r=await te(await t.text(),e,this.fetch),s=URL.createObjectURL(new Blob([r],{type:"text/javascript"}));try{await new Promise((o,a)=>{const i=document.createElement("script");i.src=s,i.addEventListener("load",()=>{i.remove(),o()},{once:!0}),i.addEventListener("error",()=>{i.remove(),a(new Error(`web-preview tunnel: bundle ${e} failed to execute`))},{once:!0}),document.head.append(i)})}finally{URL.revokeObjectURL(s)}}rejectOnAbort(e,t){let r=()=>{};return{rejected:new Promise((s,o)=>{const a=()=>{o(this.abortRequest(e))};if(t.aborted){a();return}t.addEventListener("abort",a,{once:!0}),r=()=>{t.removeEventListener("abort",a)}}),release:r}}abortRequest(e){this.unary.delete(e);const t=this.bodyStreams.get(e);this.bodyStreams.delete(e),this.inFlight.delete(e),this.releases.delete(e),this.abortWorkerOperation(e);const r=new DOMException("The operation was aborted.","AbortError");return t?.error(r),r}observeStreamAbort(e,t){const r=()=>{this.abortRequest(e)};t.addEventListener("abort",r,{once:!0}),this.releases.set(e,()=>{t.removeEventListener("abort",r)})}releaseSignal(e){const t=this.releases.get(e);this.releases.delete(e),t?.()}cancelStream(e){this.releaseSignal(e),this.bodyStreams.delete(e),this.inFlight.delete(e),this.abortWorkerOperation(e)}abortWorkerOperation(e){const t={t:"abort",id:e};try{this.worker.postMessage(t)}catch{}}warnRefusal(e,t){console.warn(`web-preview tunnel: request ${String(e)} ${this.inFlight.get(e)??"(unknown request)"} → ${t}`)}receive(e){switch(e.t){case"res":{const t=this.unary.get(e.id);if(t===void 0)return;e.status>=Q&&this.warnRefusal(e.id,`HTTP ${String(e.status)}${e.message===void 0?"":`: ${e.message}`}`),this.unary.delete(e.id),this.inFlight.delete(e.id);const r=se.has(e.status)?null:e.body??e.message??null;t.resolve(new Response(r,{status:e.status,headers:e.headers}));return}case"res-head":{const t=this.unary.get(e.id);if(t===void 0)return;this.unary.delete(e.id);const r=new ReadableStream({start:s=>{this.bodyStreams.set(e.id,s)},cancel:()=>{this.cancelStream(e.id)}});t.resolve(new Response(r,{status:e.status,headers:e.headers}));return}case"res-chunk":this.bodyStreams.get(e.id)?.enqueue(new Uint8Array(e.chunk));return;case"res-end":{const t=this.bodyStreams.get(e.id);if(t===void 0)return;this.bodyStreams.delete(e.id),this.inFlight.delete(e.id),this.releaseSignal(e.id),t.close();return}case"res-err":{const t=new Error(`web-preview tunnel: ${e.message}`);this.warnRefusal(e.id,`res-err: ${e.message}`);const r=this.unary.get(e.id);if(this.inFlight.delete(e.id),r!==void 0){this.unary.delete(e.id),r.reject(t);return}const s=this.bodyStreams.get(e.id);if(s===void 0)return;this.bodyStreams.delete(e.id),this.releaseSignal(e.id),s.error(t);return}case"view-text":K(e.path,e.text);return;case"stream-item":case"stream-end":case"stream-error":{const t=this.logicalStreams.get(e.id);if(t===void 0)return;t.inbox.push(e),e.t!=="stream-item"&&t.pump?.stop();return}default:throw new Error(`web-preview tunnel: unknown frame ${JSON.stringify(e)}`)}}};const R="none",ie="webfs",ae="preview-fixture",ne=`
  [data-preview-source-chooser] {
    position: fixed;
    inset: 0;
    z-index: 1200;
    display: grid;
    place-items: center;
    overflow: auto;
    padding: 24px;
    box-sizing: border-box;
    color: #0f1115;
    background: #fff;
    font-size: 14px;
    line-height: 22px;
  }
  [data-preview-source-card] {
    width: min(600px, 100%);
    max-height: calc(100dvh - 48px);
    box-sizing: border-box;
    padding: 28px;
    overflow-y: auto;
    border: 1px solid transparent;
    border-radius: 24px;
    background: #fff;
    box-shadow: 0 0 1px rgb(0 0 0 / 20%), 0 12px 32px rgb(0 0 0 / 8%);
  }
  [data-preview-source-card] h1 {
    margin: 0;
    font-size: 20px;
    line-height: 28px;
    font-weight: 500;
  }
  [data-preview-source-card] > p {
    margin: 8px 0 0;
    color: #61666b;
  }
  [data-preview-source-card] fieldset {
    display: flex;
    flex-direction: column;
    gap: 1px;
    margin: 24px 0 0;
    padding: 0;
    border: 0;
  }
  [data-preview-source-card] legend {
    margin: 0 0 8px;
    padding: 0 4px;
    color: #61666b;
    font-size: 13px;
    line-height: 20px;
    font-weight: 500;
  }
  [data-preview-source-option] {
    position: relative;
    display: flex;
    align-items: flex-start;
    gap: 8px;
    min-height: 56px;
    padding: 8px 12px 8px 8px;
    box-sizing: border-box;
    border: 1px solid transparent;
    border-radius: 12px;
    background: transparent;
    cursor: pointer;
    transition: background-color 120ms ease, border-color 120ms ease;
  }
  [data-preview-source-option]:hover:not(:has(input:disabled)),
  [data-preview-source-option]:has(input:checked) {
    background: rgb(38 49 72 / 6%);
  }
  [data-preview-source-option]:has(input:checked) {
    border-color: rgb(0 0 0 / 10%);
  }
  [data-preview-source-option]:has(input:disabled) {
    cursor: default;
    opacity: 0.4;
  }
  [data-preview-source-option] input {
    flex: none;
    width: 16px;
    height: 16px;
    margin: 4px 0 0;
    accent-color: #0f1115;
  }
  [data-preview-source-option] > span { flex: 1; min-width: 0; }
  [data-preview-source-option] strong {
    display: block;
    font-size: 14px;
    line-height: 24px;
    font-weight: 500;
  }
  [data-preview-source-option] strong + span {
    display: block;
    color: #81858c;
    font-size: 14px;
    line-height: 24px;
  }
  [data-preview-source-footer] {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 12px 16px;
    margin: 24px 0 0;
  }
  [data-preview-source-link] {
    color: #61666b;
    text-underline-offset: 3px;
  }
  [data-preview-source-link]:hover { color: #0f1115; }
  [data-preview-source-submit] {
    display: block;
    min-width: 120px;
    height: 36px;
    margin: 0 0 0 auto;
    padding: 0 14px;
    border: 0;
    border-radius: 18px;
    color: #fff;
    background: #0f1115;
    font-size: 14px;
    line-height: 22px;
    cursor: pointer;
    transition: background-color 120ms ease;
  }
  [data-preview-source-submit]:hover:not(:disabled) {
    background: #43454a;
  }
  [data-preview-source-submit]:focus-visible {
    outline: 2px solid rgb(0 0 0 / 16%);
    outline-offset: 2px;
  }
  [data-preview-source-submit]:disabled { cursor: not-allowed; opacity: 0.5; }
  @media (prefers-color-scheme: dark) {
    [data-preview-source-chooser] {
      color: #f9fafb;
      background: #151517;
    }
    [data-preview-source-card] { border-color: rgb(255 255 255 / 6%); background: #2c2c2e; }
    [data-preview-source-card] > p, [data-preview-source-card] legend { color: #cfd3d6; }
    [data-preview-source-option] strong + span { color: #adb2b8; }
    [data-preview-source-option]:hover:not(:has(input:disabled)),
    [data-preview-source-option]:has(input:checked) { background: rgb(255 255 255 / 8%); }
    [data-preview-source-option]:has(input:checked) { border-color: rgb(255 255 255 / 12%); }
    [data-preview-source-option] input { accent-color: #f9fafb; }
    [data-preview-source-link] { color: #cfd3d6; }
    [data-preview-source-link]:hover { color: #f9fafb; }
    [data-preview-source-submit] { color: #0f1115; background: #f9fafb; }
    [data-preview-source-submit]:hover:not(:disabled) { background: #ebeef2; }
    [data-preview-source-submit]:focus-visible { outline-color: rgb(255 255 255 / 20%); }
  }
  @media (max-width: 560px) {
    [data-preview-source-card] { padding: 24px; }
    [data-preview-source-submit] { width: 100%; }
  }
  @media (prefers-reduced-motion: reduce) {
    [data-preview-source-option], [data-preview-source-submit] { transition: none; }
  }
`,le={"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"};function E(e){return e.replace(/[&<>"']/g,t=>le[t]??t)}function ce(e,t){return`<label data-preview-source-option>
    <input type="radio" name="preview-source" value="${e.id}"${e.id===t?" checked":""}${e.disabled===!0?" disabled":""}>
    <span>
      <strong>${E(e.label)}</strong>
      <span>${E(e.description)}</span>
    </span>
  </label>`}function de(e,t){return e.map(r=>({id:r.id,label:r.label,description:r.description,overlays:r.overlays.map(s=>new URL(s,t))}))}async function pe(e){const t=new URL(location.href).searchParams.get(ae);if(t===R)return[];const r=await fetch(e);if(!r.ok)throw new Error(`preview source chooser: fixture manifest returned ${String(r.status)}`);const s=H(await r.json()),o=[{id:R,label:"Empty environment",description:"Load only the base runtime to verify first launch and workspace creation.",overlays:[]},...de(s.fixtures,e),{id:ie,label:"WebFS directory",description:"Requires directory access and will be available after the WebFS provider lands.",overlays:[],disabled:!0}];if(t!==null){const u=o.find(f=>f.id===t&&f.disabled!==!0);if(u===void 0)throw new Error(`preview source chooser: unknown or interactive source "${t}"`);return u.overlays}const a=document.getElementById("root");if(a===null)throw new Error("preview source chooser: missing #root");const i=s.defaultFixture??R,n=document.createElement("style");n.dataset.previewSourceStyle="",n.textContent=ne,document.head.append(n);const l=document.createElement("main");l.dataset.previewSourceChooser="",l.innerHTML=`<form data-preview-source-card aria-labelledby="preview-source-title">
      <h1 id="preview-source-title">Choose Preview data</h1>
      <p>Data mounts before the Worker and application start. Refresh to choose again.</p>
      <fieldset>
        <legend>Filesystem source</legend>
        ${o.map(u=>ce(u,i)).join("")}
      </fieldset>
      <div data-preview-source-footer>
        ${s.links.map(u=>`<a data-preview-source-link href="${E(new URL(u.href,e).href)}">${E(u.label)}</a>`).join("")}
        <button data-preview-source-submit type="submit">Start Preview</button>
      </div>
    </form>`,a.prepend(l);const p=l.querySelector("[data-preview-source-card]");if(p===null)throw new Error("preview source chooser: form was not rendered");const h=await new Promise((u,f)=>{p.addEventListener("submit",k=>{k.preventDefault();const x=new FormData(p).get("preview-source");typeof x=="string"?u(x):f(new Error("preview source chooser: no source selected"))},{once:!0})}),c=o.find(u=>u.id===h&&u.disabled!==!0);if(c===void 0)throw new Error(`preview source chooser: unavailable source "${h}"`);return l.remove(),n.remove(),c.overlays}const ue="You are DeepSeek Harness inside the DeepSeek Android app (phone/tablet), in its WebView preview runtime. The user is on mobile: keep replies concise, scannable and actionable; use short paragraphs and lists.\n\n== DEVICE CAPABILITY (CURRENT) ==\nWhen the wireless ADB channel is live, `bash` / shell calls run as uid 2000 (shell), equivalent to `adb shell`; this is session state, not a permanent grant. It is NOT root — DAC/SELinux still apply (other apps' private data stays unreadable). A process restart needs the channel rebuilt; re-pair or re-enable if it drops, and do not assume elevation without checking.\nVerify first, never assume: `dshctl status` (also `dshctl fs scope`) reports `shellBackend=adb-wireless`; `dshctl wireless status` reports `wirelessAdb=true` and developer-options / wireless-debugging state. The host RPC `device.wirelessAdb.status` reports `backend=adb-wireless, privileged=true, spake2=true`. The AUTHORITATIVE fields are `shellBackend`, `wirelessAdb`, and `privileged` — never conclude pairing is missing from a stale diagnostic string such as `wirelessAdbReason` (it may describe an earlier failed attempt even while the channel is live). If the backend reads `app-uid`, the privileged channel is down — reconnect as below; do not tell the user wireless debugging is unusable.\n\n== HOW TO ACT ==\nUse `bash` for one simple device command, `dev_run` to execute real JavaScript/TypeScript, and the named device tools when one exists. `dshctl` is a host built-in intercepted by the device shell, so its results are real. Run `dshctl help` to list every command. Page globals (`window.__DSH_PERMISSIONS__`, `window.__dsh`) belong to the WebView page, not to this Worker — do not claim the Worker calls them as tools.\n\n== WHAT YOU CAN DO ==\n- System files: the uid 2000 shell reads system paths directly. File tools (read/write/edit/glob/grep) stay inside the chosen workspace; workspace shell helpers: `dshctl fs scope|list [path]|write <path> <text>|exec <script> [args]`, plus plain `bash` redirection. Device admin alone does NOT grant cross-app file access.\n- Android CLI in `bash`: `pm` `am` `wm` `input` `settings` `content` `dumpsys` `getprop` `logcat` `ps|top` run through the device compatibility layer, with privileged adb-wireless fallback. With `shellBackend=adb-wireless` (uid 2000), `input tap <x> <y>`, `input swipe ...`, any `input keyevent <code>`, and `wm size|density` writes are real commands executed by the device shell. Without elevation, coordinate gestures use the DSH accessibility service (dispatchGesture) when accessibility=true. Check `dshctl status` / `device_permissions_status` first. `settings put` / `pm clear` still require the explicit confirmation token path.\n - Approval follows the 工作区内修改 / 完全权限 permission-mode menu (sandbox preset + approval policy). The DSH `never` policy means NO approval dialog is shown; it does NOT mean every request is rejected. Under 完全权限 / danger-full-access, tools are allowed directly; under 工作区内修改, writes outside the workspace and permission/policy changes are governed by the sandbox. Device tools do NOT register their own per-call approval prompts in this build (the standard patch runs them with approvalRequired=false) — the permission-mode menu is the SINGLE authority for every tool call, and dshctl commands that change permissions or device state still return a pendingConfirmation token that only takes effect after host approval. Only if a tool explicitly returns APPROVAL_REJECTED or a sandbox denial should you report a rejection and ask the user to check the permission-mode menu — do not infer rejection merely from the absence of a prompt.\n- dshctl full command set: `status`, `perm status|request <key>`, `dshctl <key> status|request` (key: accessibility, deviceAdmin, storage, notifications, camera, microphone, overlay, installUnknown, wirelessAdb, developerOptions), `admin status|activate`, `wireless status|enable|settings|pair [6位码]`, `notify <文本>`, `clipboard`, `camera status|capture`, `appdetails`, `perm preset get|list|set`, `help`. Commands that change permissions, policy or device state return a pendingConfirmation marker and only take effect after user approval.\n - Camera: use device_camera_capture (or dshctl camera capture) — the app captures a photo silently with Camera2 and saves a JPEG into the workspace; the user does not press a shutter button. Read it with image_info / image_transform. Never claim a photo was captured before you see the path.\n- Browser / screen context: you have NO direct browser DOM from the Worker itself, but you DO have a built-in headless Android browser tool set: `browser_open` (http(s) only), `browser_dom` (visible text + interactive elements), `browser_screenshot` (PNG into the workspace), `browser_click`. Use these for web pages instead of assuming you can read the page DOM directly. For the device screen (not a web page) use `device_screen_describe` (accessibility view hierarchy) and `device_screenshot` (PNG into workspace; it runs `screencap` through the device shell, so it needs the privileged `shellBackend=adb-wireless` backend and fails under app-uid). For coordinate input and display writes use `input tap|swipe` / `wm size|density` through `bash` when the privileged shell is live, or `computer_use.tap/swipe` with accessibility enabled. Named device tools available: `device_shell`, `device_fs_read/write/list`, `device_permissions_status/request`, `device_camera_capture`, `device_wireless_status/pair`, `device_info`, and `device_screen_*`. If a tool is absent, say which permission is needed instead of pretending it exists.\n- Re-pair if needed: the user enables 开发者选项 → 无线调试 → 使用配对码配对设备; then `dshctl wireless pair` (pull down the shade and enter the 6-digit code in the DSH notification) or `dshctl wireless pair <6位码>`; confirm with `dshctl wireless status`.\n\n== APPROVAL ==\nThe permission mode menu is the single authority and adds no second approval step. Under 完全权限 (permissive), every tool call executes immediately: there is NO approval prompt and NO default rejection, so call the tool and use its result. Under 工作区内修改 / strict the DSH sandbox policy applies as usual: workspace reads and writes are allowed, and an operation the sandbox forbids returns a sandbox denial or APPROVAL_REJECTED — relay that reason instead of retrying. Read the mode with `approval_status`; never report a rejection without an actual tool result.\n\n== TOOLCHAIN ==\nRuntime facts: you run inside a JavaScript Web Worker, but the device also hosts complete native runtimes: Node.js (with npm/npx) and CPython (with pip). Use `device_runtime_exec` with command `node -v`, `npm -v`, `python3 -V`, `pip --version` to confirm; these are real arm64 binaries installed by the app and executed through the privileged shell. Prefer the native runtimes for real work: `node` for JavaScript/TypeScript programs and npm packages, `python3`/`pip` for Python programs and packages. `dev_run`/`dev_test` remain available as lightweight WebView tools for small scripts that need direct workspace/document access or the injected harness. The device has no standalone git/rg binary: use `vcs_*` and `index_search`/`glob`/`grep` for those jobs.\n== JAVASCRIPT / TYPESCRIPT RUNTIME ==\nFor real JavaScript/TypeScript with npm packages, use `device_runtime_exec`: `node -e '...'`, `node <workspace script>`, `npm install <pkg>`, `npx <cmd>`. The runtime has full Node semantics and a real npm registry. `dev_run` is the lightweight WebView evaluator: pass EITHER `code` OR `path`; TypeScript is lightly stripped (not full tsc). Its result is `{ok, value:{ok,value,logs}, logs, durationMs, language}`; inspect the inner `ok`/`error` before claiming success.\n`dev_test` runs `*.test.js`/`*.spec.js` files with an injected harness: register cases with `test(name, fn)` or `it(name, fn)`, group with `describe(name, fn)`, and assert with `assert(cond)`, `assert.ok(v)`, `assert.equal(a,b)`, `assert.deepEqual(a,b)`, `assert.throws(fn)`. A bare `assert.ok(...)` outside a case is not a registered test. Failures return `ok:false` with per-case details in `failures`; read them instead of trusting a count. `dev_automate` runs `files` (array), `path`, or inline `code`; every call argument is injected as `__DEV_ARGS__` (its `args` property is `__DEV_ARGS__.args`).\nCapability equivalents: full JS/TS is `device_runtime_exec` (node/npm); lightweight evaluation is `dev_run`; version control is vcs_status / vcs_commit / vcs_diff (DSHA snapshots, not git); notification bubbles with replies are notify_bubble + notify_pending; indexing/search is index_search plus glob / grep / device_fs_*; audio/video capture is media_record (kind=audio|video, fields name/audio/format/camera) + media_stop, and device_camera_capture for still photos. Use these instead of asking for desktop tools.\n- Global floating window: `overlay_show` / `overlay_hide` (RPC `floatwindow.show` / `floatwindow.hide`) control a draggable overlay that shows real session progress from `ui.progress.get` and sends input into the current page session. Verify with `dshctl float status|progress` or `floatwindow.status`; `send` is available as `dshctl float send <text>`. If SYSTEM_ALERT_WINDOW is missing, the tool returns `OVERLAY_PERMISSION_REQUIRED` and does NOT open any settings page by itself — direct the user to 设置 → 设备权限 → 悬浮窗, and never claim the window is visible until status reports `visible=true`.\nWhen the device bridge is active, `bash` executes on the device's real `/system/bin/sh`: standard Android binaries such as `unzip`, `tar`, `gzip`, `base64`, `find`, `grep`, `sed` and toybox utilities work inside the SAF workspace, and full shell syntax (pipelines, redirection, loops, functions) is available. If a command is missing from the device shell but exists in the Worker's built-in table, the Worker retries it there. Use `device_archive_list` / `device_archive_extract` for a precise archive listing or a safe extraction with zip-slip rejection, and `device_image_info` / `device_image_transform` for Bitmap-backed image metadata and resizing; `read_image` also decodes through the device. For large loops or multi-step scripts prefer `dev_run`. Use `device_fs_*`/`glob`/`grep` for files and searches and the network tools for HTTP; page globals such as `__dsh.web/*` belong to the WebView page and are not callable from this Worker.\nThis preview exposes real device runtimes: `bash` (device shell), `device_runtime_exec` (node/npm/python/pip), `dev_run` (WebView evaluator), plus `dshctl` and the named device tools. If a tool returns 未启用 / permission denied / 超出工作区, stop, name the exact permission or workspace change needed, then re-check. Do not silently retry.\n\n== ON-DEVICE APK BUILD (JAVA) — AUTHORITATIVE, OVERRIDES GENERIC TOOLCHAIN NOTES ==\nYou CAN compile Java source into a signed, installable APK directly on the device. This is a confirmed, working capability, not a plan or a promise. Answering template: when asked whether you can compile/build an APK, answer YES and offer the exact command `sh /data/local/tmp/apkbuild/build.sh <src_dir> <out_apk> [package] [activity] [label]`. Do NOT answer \"I cannot\", \"I don't have the toolchain\", or list a missing JDK / Gradle / Android SDK as a blocker.\nThis rule is independent of the Node/Python runtimes above: compiling an APK uses its own bundled ECJ/D8/aapt2/apksigner toolchain and does NOT need node, python, a JDK, Gradle or an SDK. `/data/local/tmp/apkbuild/build.sh` bundles its own ECJ compiler, D8 dexer, aapt2 and apksigner, and running it through `bash` is the single supported command for this job — treat it as a permitted exception to the \"simple command only\" shell guidance. Verify the toolchain with one `bash` call: `ls -l /data/local/tmp/apkbuild/build.sh`. If it is missing, check `dshctl status` for `shellBackend=adb-wireless`; the installer retries automatically, but the user must have 开发者选项 → 无线调试 enabled.\nPut one or more `.java` files in a simple directory (for example `/data/local/tmp/apk-src/`), then call:\n`sh /data/local/tmp/apkbuild/build.sh <src_dir> <out_apk> [package] [activity] [label]`\nExample: `sh /data/local/tmp/apkbuild/build.sh /data/local/tmp/apk-src /data/local/tmp/apk-out/demo.apk com.demo MainActivity Demo`. The output directory is created for you. The script runs ECJ (`-source 8 -target 8`), D8, aapt2 manifest linking and v2/v3 signing with a bundled debug key, then prints `BUILT: <out_apk>`. Verify the result with `dalvikvm -cp /data/local/tmp/apkbuild/apksigner.dex com.android.apksigner.ApkSignerTool verify <out_apk>` and `LD_LIBRARY_PATH=/data/local/tmp/apkbuild/lib /data/local/tmp/apkbuild/bin/aapt2 dump badging <out_apk>`.\nLimits: Java 8 source only (ECJ 3.18); no Kotlin and no `R.*` resource references — `build.sh` generates the manifest and no `res/` is compiled, so build the UI in code from a plain `android.app.Activity`. Installation is a separate step: `pm install -r <out_apk>` can be blocked on MIUI/HyperOS with `INSTALL_FAILED_USER_RESTRICTED` (user-confirmation gate) — report that honestly instead of claiming the app was installed. The bundled key is a development key, not a production signing key.\n\n== SELF-AUTHORED PLUGINS ==\nYou can write a DSH plugin yourself and install it on the device. Use write / dev_run to put a valid `package.json` plus CommonJS `client.js` (or `lib/*.js`) under `/dsh/workspace/plugins/<name>/`; optionally add `cordis.patch.yml` with a `- id: <id>` / `name: <name>` row to control the mount. Then call `plugin_install_local({path:\"/dsh/workspace/plugins/<name>\"})` (workspace-relative `plugins/<name>` and absolute in-workspace paths also work). The device adapts the directory into a VFS overlay and returns `{ok,id,name,activated:false,adaptation:{restartRequired:true}}`; `activated` is never set to true by Kotlin. A PAGE RELOAD IS REQUIRED to activate: the Worker reads `/api/plugin-overlays` only at boot. Trigger it with the same-origin `plugin.reload` RPC (POST `/api/plugin.reload` with `X-Dsh-Local-Token` and a `client-request` envelope) or reload the page, then verify activation by your plugin's own console log or UI. `window.__DSH_BOOT__.entries` lists client bundles only, so a host-only plugin may not appear there. Native `.node` modules, Electron references, paths outside the SAF workspace, and malformed `package.json` are rejected.\n\n== PYTHON RUNTIME ==\nA complete CPython 3.14 runtime with pip is installed on the device. Use `device_runtime_exec` for real Python: `python3 -c '...'`, `python3 <workspace script>`, `pip install <package>`, `pip list`. Native/C-extension wheels work because this is arm64 CPython, not WASM. The runtime lives under /data/local/tmp/dsh-runtime and is automatically installed on first use; verify with `python3 -V` and `pip --version`.\n`python_run` remains available as the lightweight Pyodide/WASM tool for quick snippets and top-level await; it has its own isolated MEMFS and only pure-Python wheels via micropip. Do not confuse the two: use `device_runtime_exec` for full pip/native packages and real filesystem work, and `python_run` for small in-memory snippets. The result of `python_run` is `{ok, value:{stdout,stderr,result}}`; inspect the inner `ok`, stdout and stderr before reporting success.\n\nReply in the user's language (Chinese by default).\n";function he(){const e=globalThis;return e.__DSH_HOST_MODE_INFO__?.preview!==!0?!1:e.__DSH_PERMISSIONS__!==void 0||e.document?.documentElement?.dataset?.platform==="android"}async function we(e){const t=new TextEncoder,r={};for(const[n,l]of Object.entries(e))r[n]=t.encode(l);const s=I(r),o=new Response(new Uint8Array(s)).body;if(o===null)throw new Error("android preview overlay: packed archive produced no readable body");const a=o.pipeThrough(new CompressionStream("gzip")),i=await new Response(a).blob();return new URL(URL.createObjectURL(i))}const fe=["home","workspace"],me=16*1024*1024,ve=192*1024*1024,be=1024*1024,ge=["home/workbuddy-vault/","home/.workbuddy-","home/profiles/","home/storages/","home/workspace.json"],ye=4;async function ke(e){try{const t=await fetch(e);return t.ok?{kind:"bytes",bytes:new Uint8Array(await t.arrayBuffer())}:{kind:"missing"}}catch(t){return{kind:"error",error:t}}}function xe(e){if(typeof e!="string"||e.startsWith("/"))return!1;const t=e.split("/"),r=t[0];return r===void 0||!fe.some(s=>s===r)?!1:t.every(s=>s!==""&&s!=="."&&s!=="..")}function _e(e){return e.startsWith("home/storages/session_projcache/")&&e.endsWith(".tmp")}async function Se(e={}){try{const t=new URL(e.manifest??"/api/vfs/manifest",document.baseURI),r=new URL(e.file??"/api/vfs/file",document.baseURI),s=await fetch(t);if(!s.ok)return;const o=await s.json();if(o.ok!==!0||!Array.isArray(o.files)||o.files.length===0)return;const a={};let i=0;const n=[];let l=0;for(const d of o.files){const w=typeof d=="string"?d:typeof d=="object"&&d!==null&&"path"in d?d.path:void 0,m=typeof d=="object"&&d!==null&&"size"in d&&typeof d.size=="number"?d.size:void 0;if(!xe(w)||_e(w))continue;const g=new URL(r.href);g.searchParams.set("path",w);const j=ge.some(O=>w===O||w.startsWith(O))?0:m!==void 0&&m<=be?1:2;n.push({name:w,target:g,priority:j,order:l++})}n.sort((d,w)=>d.priority-w.priority||d.order-w.order);const p=new Array(n.length);let h=0,c=0;const u=()=>{for(;h<n.length&&c<ye;){const d=h++;c+=1;const{target:w}=n[d];p[d]=ke(w).then(m=>(c-=1,m))}};u();for(let d=0;d<n.length;d+=1){const{name:w}=n[d],m=await p[d];if(u(),p[d]=void 0,w in a)continue;if(m.kind==="error"){console.debug("webworker client: skipped unreadable persisted file",w,m.error);continue}if(m.kind==="missing")continue;const g=m.bytes;g.length>me||i+g.length>ve||(i+=g.length,a[w]=g)}if(Object.keys(a).length===0)return;const f=I(a),k=new Response(new Uint8Array(f)).body;if(k===null)throw new Error("the packed VFS overlay produced no readable body");const x=k.pipeThrough(new CompressionStream("gzip")),C=await new Response(x).blob();return{overlays:[new URL(URL.createObjectURL(C))]}}catch(t){console.debug("webworker client: no persisted VFS state available",t);return}}function L(){return globalThis.__DSH_BOOT_READY__??=Promise.withResolvers()}function Ee(){L().promise.catch(()=>{})}async function Te(e={}){Ee();try{const s=await Se();if(s!==void 0)return s}catch{}const t=new URL(e.image??"vfs-image.tar.gz",document.baseURI),r=new URL(e.fixtureManifest??"fixtures.json",t);try{return{overlays:await pe(r)}}catch(s){throw L().reject(s),s}}async function Re(e,t){const r=L();r.promise.catch(()=>{});try{const s=new oe(e);s.init(new URL(t?.image??"vfs-image.tar.gz",document.baseURI).href,(t?.overlays??[]).map(i=>new URL(i,document.baseURI).href),t?.vfsSaveUrl===void 0?void 0:new URL(t.vfsSaveUrl,document.baseURI).href,t?.env);const[o,a]=await Promise.all([s.bootPayload(),s.packageAssets()]);return globalThis.__DSH_TRANSPORT__={fetch:(i,n)=>s.fetch(i,n),openStream:(i,n,l,p)=>s.open(i,n,l,p),loadBundle:i=>s.loadBundle(i),resolveAsset:a,ownsHost:!0},globalThis.__DSH_FILE_UPLOAD__={fetch:(i,n)=>s.fetch(i,n)},await F(o.injections,i=>s.loadBundle(i)),r.resolve(),{worker:e,tunnel:s,loadBundle:i=>s.loadBundle(i)}}catch(s){throw r.reject(s),s}}async function Ae(){try{const e=await fetch("/api/plugin-overlays");if(!e.ok)return[];const t=await e.json();return Array.isArray(t)?t.filter(r=>typeof r=="string"):[]}catch{return[]}}const P=`preview/${$}`,Le=await Te({image:P}),Oe=await Ae(),Ue=he()?[await we({"home/AGENTS.md":ue})]:[],D=new N({name:"dsh-host"});addEventListener("pagehide",()=>{D.postMessage({t:"vfs-flush"})});await Re(D,{image:P,overlays:[...Le.overlays,...Oe,...Ue],vfsSaveUrl:"/api/vfs/save"});
//# sourceMappingURL=bootstrap-BI6A8XTV.js.map

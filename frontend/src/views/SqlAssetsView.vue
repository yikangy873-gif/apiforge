<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute } from 'vue-router'
import * as api from '../api/client'
import type { App, Datasource, SqlAsset, SqlAssetInput, SqlAssetReference, RealScriptTest } from '../types'
import CodeEditor from '../components/CodeEditor.vue'
import FlowParams from '../components/editor/FlowParams.vue'
import ResultPanel from '../components/editor/ResultPanel.vue'
const route=useRoute(), app=ref<App|null>(null),assets=ref<SqlAsset[]>([]),sources=ref<Datasource[]>([])
const selected=ref<SqlAsset|null>(null),form=ref<SqlAssetInput>(blank()),saved=ref(''),error=ref(''),notice=ref(''),busy=ref(false)
const references=ref<SqlAssetReference[]>([]),revision=ref(0),payload=ref('{}'),result=ref<RealScriptTest|null>(null)
let generation=0
const resultStamp=ref(''),paramsProblem=ref(''),search=ref('')
const filteredAssets=computed(()=>assets.value.filter(a=>(a.name+' '+a.code).toLowerCase().includes(search.value.toLowerCase())))
const dirty=computed(()=>JSON.stringify(form.value)!==saved.value||!!paramsProblem.value)
const preview=computed(()=>selected.value?.revisions.find(r=>r.revision===revision.value))
const testStamp=computed(()=>JSON.stringify([selected.value?.id,revision.value,payload.value]))
const expired=computed(()=>!!result.value&&resultStamp.value!==testStamp.value)
function blank():SqlAssetInput{return {code:'',name:'',datasourceId:'',sql:'',params:[]}}
function message(e:unknown){return e instanceof Error?e.message:'请求失败'}
async function load(){
 const token=++generation;busy.value=true
 try {const id=String(route.params.appId);const [a,list,ds]=await Promise.all([api.getApp(id),api.listSqlAssets(id),api.listDatasources()]);if(token!==generation)return;app.value=a;assets.value=list;sources.value=ds;reset()}
 catch(e){if(token===generation)error.value=message(e)}finally{if(token===generation)busy.value=false}
}
function reset(){paramsProblem.value='';selected.value=null;form.value=blank();saved.value=JSON.stringify(form.value);references.value=[];revision.value=0;result.value=null;error.value='';notice.value=''}
function create(){if(busy.value||(dirty.value&&!window.confirm('放弃当前 SQL 草稿修改？')))return;++generation;reset()}
async function select(asset:SqlAsset){
 if(busy.value||(dirty.value&&!window.confirm('放弃当前 SQL 草稿修改？')))return
 const token=++generation;fill(asset);references.value=[]
 try{const refs=await api.sqlAssetReferences(asset.appId,asset.id);if(token===generation)references.value=refs}catch(e){if(token===generation)error.value=message(e)}
}
function fill(asset:SqlAsset){paramsProblem.value='';selected.value=asset;const latest=asset.revisions.find(r=>r.revision===asset.latestRevision)!;form.value={code:asset.code,name:asset.name,datasourceId:latest.datasourceId,sql:latest.sql,params:JSON.parse(JSON.stringify(latest.params)),rowVersion:asset.rowVersion};saved.value=JSON.stringify(form.value);revision.value=asset.latestRevision;error.value='';notice.value='';result.value=null}
async function save(){
 if(!app.value||busy.value)return
 if(paramsProblem.value){error.value=paramsProblem.value;return}
 const token=++generation,appId=app.value.id,assetId=selected.value?.id,input=JSON.parse(JSON.stringify(form.value)) as SqlAssetInput
 busy.value=true;error.value=''
 try{const asset=assetId?await api.updateSqlAsset(appId,assetId,input):await api.createSqlAsset(appId,input);if(token!==generation)return;fill(asset);const list=await api.listSqlAssets(appId);if(token!==generation)return;assets.value=list;notice.value=`已保存为 v${asset.latestRevision}。现有接口仍引用原版本。`}
 catch(e){if(token===generation)error.value=message(e)}finally{if(token===generation)busy.value=false}
}
async function test(){
 if(!selected.value||busy.value)return
 error.value='';let value:unknown;try{value=JSON.parse(payload.value);if(!value||typeof value!=='object'||Array.isArray(value))throw new Error()}catch{error.value='测试参数须为 JSON 对象';return}
 const token=++generation,asset=selected.value,version=revision.value,stamp=testStamp.value
 busy.value=true
 try{const answer=await api.testSqlAsset(asset.appId,asset.id,version,value);if(token!==generation)return;result.value=answer;resultStamp.value=stamp}
 catch(e){if(token===generation)error.value=message(e)}finally{if(token===generation)busy.value=false}
}
async function remove(){
 if(!selected.value||busy.value||!window.confirm(`删除 SQL「${selected.value.name}」及其全部版本？已被引用的 SQL 无法删除。`))return
 const token=++generation,asset=selected.value;busy.value=true
 try{await api.deleteSqlAsset(asset.appId,asset.id);if(token===generation)await load()}catch(e){if(token===generation)error.value=message(e)}finally{if(token===generation)busy.value=false}
}
function restore(){if(!preview.value||busy.value)return;form.value={...form.value,sql:preview.value.sql,datasourceId:preview.value.datasourceId,params:JSON.parse(JSON.stringify(preview.value.params))};notice.value='历史版本已复制到编辑区，保存后生成新版本。'}
onMounted(load);watch(()=>route.params.appId,load)
onBeforeRouteLeave(()=>!busy.value&&(!dirty.value||window.confirm('SQL 草稿尚未保存，确定离开？')))
</script>
<template><div class="asset-page"><div class="crumb"><RouterLink :to="`/apps/${route.params.appId}`">{{ app?.name || '应用' }}</RouterLink> / SQL 库</div><header><div><h1>SQL 库</h1><p>在应用内复用 SQL，以固定版本接入流程。</p></div><button class="btn" :disabled="busy" @click="create">新建 SQL</button></header><p v-if="error" class="badbox">{{ error }}</p><p v-if="notice" class="notice">{{ notice }}</p><div class="asset-layout"><aside><input v-model="search" placeholder="搜索 SQL 名称或标识" aria-label="搜索 SQL" style="width:100%;margin-bottom:12px" /><p v-if="!assets.length" class="hint">还没有 SQL。保存第一条后即可被流程引用。</p><button v-for="asset in filteredAssets" :key="asset.id" :class="['asset-item',{active:selected?.id===asset.id}]" :disabled="busy" @click="select(asset)"><strong>{{ asset.name }}</strong><span>{{ asset.code }} · v{{ asset.latestRevision }}</span></button></aside><main><fieldset :disabled="busy" class="editor-fields"><section class="card"><div class="heading"><h2>{{ selected?'编辑并创建新版本':'新建 SQL' }} <small v-if="dirty">未保存</small></h2><button class="btn" :disabled="busy||!dirty" @click="save">{{ busy?'处理中…':'保存新版本' }}</button></div><div class="fields"><label>名称<input v-model="form.name" /></label><label>稳定标识<input v-model="form.code" :disabled="!!selected" placeholder="customer_by_id" /></label><label>数据源<select v-model="form.datasourceId"><option value="">选择数据源</option><option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }}</option></select></label></div><CodeEditor v-model="form.sql" label="SQL 库编辑器" /><FlowParams :key="selected?.id??'new'" v-model="form.params" @invalid="paramsProblem=$event" /></section>
<section v-if="selected" class="card"><div class="heading"><h2>版本与测试</h2><select v-model.number="revision" aria-label="历史版本" @change="result=null"><option v-for="r in selected.revisions" :key="r.revision" :value="r.revision">v{{ r.revision }} · {{ r.createdAt }}</option></select></div><pre class="sql-preview">{{ preview?.sql }}</pre><button class="btn ghost btn-sm" :disabled="busy" @click="restore">将此版本复制为新草稿</button><label>测试参数 JSON<textarea v-model="payload" rows="4" spellcheck="false" /></label><p class="hint">执行已保存的 v{{ revision }}，所有事务写入回滚。</p><button class="btn line" :disabled="busy" @click="test">测试此版本</button><ResultPanel :value="result" :expired="expired" :unsaved-test="false" :historical="false" :testing="busy" /></section>
<section v-if="selected" class="card"><h2>引用关系</h2><p v-if="!references.length" class="hint">没有接口引用。</p><div v-for="(r,i) in references" :key="i" class="reference"><RouterLink :to="`/apps/${app?.id}/endpoints/${r.endpointId}`">{{ r.endpointName||r.name||r.endpointId }}</RouterLink><span>{{ r.stepName }} · {{ r.kind==='published'?'已发布':r.kind==='history'?'历史版本':'草稿' }}</span></div><button class="delete" :disabled="busy||references.length>0" @click="remove">删除 SQL 及全部版本</button></section></fieldset></main></div></div></template>
<style scoped>.editor-fields{display:contents;border:0;padding:0;margin:0}.asset-page{max-width:1300px;margin:auto}.crumb{font-size:12px;color:#8592a3;margin-bottom:18px}header,.heading{display:flex;justify-content:space-between;align-items:center;gap:12px}header h1{font-size:24px}header p,.hint{font-size:12px;color:#8290a3;line-height:1.7}.asset-layout{display:grid;grid-template-columns:230px minmax(0,1fr);gap:20px;margin-top:20px}.asset-item{display:flex;flex-direction:column;width:100%;text-align:left;gap:6px;border:1px solid transparent;background:transparent;padding:14px;border-radius:7px;cursor:pointer;color:#465a73}.asset-item.active{background:#eaf2ff;border-color:#d5e4fd}.asset-item span{font-size:11px;color:#8191a8}.card{border:1px solid #e3e9f1;background:white;padding:22px;border-radius:9px;margin-bottom:16px;min-width:0}.card h2{font-size:15px}.card label{display:flex;flex-direction:column;gap:7px;font-size:12px;color:#738298}.fields{display:grid;grid-template-columns:1fr 1fr 1fr;gap:12px;margin:16px 0}.card textarea{font:12px/1.7 ui-monospace,monospace;padding:12px;margin-top:6px}.sql-preview{background:#f4f7fb;padding:14px;white-space:pre-wrap;font-size:12px}.reference{display:flex;gap:12px;font-size:12px;padding:8px 0}.reference span{color:#8896a8}.delete{border:0;background:transparent;color:#b65a65;font-size:12px;margin-top:20px;cursor:pointer}.delete:disabled{opacity:.4}small{font-size:11px;color:#bd9056}.notice{padding:10px;background:#edf8f1;color:#478064;font-size:12px}@media(max-width:850px){.asset-layout{grid-template-columns:1fr}.asset-layout aside{display:flex;overflow:auto}.asset-item{min-width:160px}.fields{grid-template-columns:1fr}}</style>

"""Interfaz web: uvicorn traducir_pdf.web:app --port 8000"""
import shutil
import tempfile
import threading
import uuid
from pathlib import Path

from fastapi import FastAPI, File, Form, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse

from .core import translate_pdf

app = FastAPI(title="Traducir PDF")
WORK = Path(tempfile.mkdtemp(prefix="traducir-web-"))
JOBS: dict[str, dict] = {}

PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Traducir PDF</title>
<style>body{font:16px system-ui;max-width:560px;margin:8vh auto;padding:0 16px;color:#222}
.box{border:2px dashed #888;border-radius:12px;padding:32px;text-align:center}
button,select{font:inherit;padding:10px 16px;margin-top:12px}progress{width:100%;margin-top:16px}
a.d{display:inline-block;margin-top:16px;font-weight:600}</style>
<h1>Traducir PDF · EN → ES</h1>
<div class=box><input type=file id=f accept=application/pdf><br>
<select id=m><option value=auto>Motor: automático</option><option value=argos>Argos (offline)</option>
<option value=google>Google</option><option value=gemini>Gemini Flash-Lite (API key gratuita)</option><option value=claude>Claude (API key)</option></select><br>
<label><input type=checkbox id=c> No traducir comandos ni código (Linux, Python, hacking…)</label><br>
<input id=x placeholder="Términos extra a no traducir (coma)" style="width:90%;margin-top:8px"><br>
<button onclick=go()>Traducir</button><progress id=p value=0 max=100 hidden></progress><div id=s></div></div>
<script>
async function go(){const f=document.getElementById('f').files[0];if(!f)return;
const fd=new FormData();fd.append('file',f);fd.append('motor',m.value);fd.append('proteger',c.checked);fd.append('extra',x.value);s.textContent='Subiendo…';
const {id}=await (await fetch('/api/jobs',{method:'POST',body:fd})).json();p.hidden=false;
const t=setInterval(async()=>{const j=await (await fetch('/api/jobs/'+id)).json();
p.value=j.total?100*j.done/j.total:0;s.textContent=j.status==='error'?'Error: '+j.error:`${j.done}/${j.total} páginas`;
if(j.status==='done'){clearInterval(t);s.innerHTML='<a class=d href=/api/jobs/'+id+'/download>Descargar PDF traducido</a><pre style=text-align:left;font-size:13px>'+Object.entries(j.report).map(([k,v])=>k.replaceAll('_',' ')+': '+v).join('\n')+'</pre>'}
if(j.status==='error')clearInterval(t)},1000)}
</script>"""


@app.get("/", response_class=HTMLResponse)
def index():
    return PAGE


def _run(job_id, src, dst, motor, protect, extra):
    job = JOBS[job_id]

    def prog(d, t):
        job["done"], job["total"] = d, t

    try:
        job["report"] = translate_pdf(src, dst, motor, progress=prog, protect_code=protect, extra_terms=extra)
        job["status"] = "done"
    except Exception as e:
        job["status"], job["error"] = "error", str(e)


@app.post("/api/jobs")
async def create(file: UploadFile = File(...), motor: str = Form("auto"),
                 proteger: bool = Form(False), extra: str = Form("")):
    jid = uuid.uuid4().hex
    d = WORK / jid
    d.mkdir()
    src, dst = d / "in.pdf", d / "out.pdf"
    with open(src, "wb") as fh:  # streaming: no carga el archivo entero en RAM
        shutil.copyfileobj(file.file, fh, 1024 * 1024)
    JOBS[jid] = dict(status="running", done=0, total=0, name=Path(file.filename or "documento.pdf").stem)
    threading.Thread(target=_run, args=(jid, src, dst, motor, proteger or bool(extra.strip()), [t for t in extra.split(',') if t.strip()]), daemon=True).start()
    return {"id": jid}


@app.get("/api/jobs/{jid}")
def status(jid: str):
    return JOBS.get(jid) or JSONResponse({"error": "no existe"}, 404)


@app.get("/api/jobs/{jid}/download")
def download(jid: str):
    job = JOBS.get(jid)
    if not job or job["status"] != "done":
        return JSONResponse({"error": "no listo"}, 404)
    return FileResponse(WORK / jid / "out.pdf", filename=f"{job['name']}.es.pdf", media_type="application/pdf")

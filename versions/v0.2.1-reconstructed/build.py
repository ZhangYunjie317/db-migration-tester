import zipfile,glob,pathlib
out="build/db-migration-tester.jar"
seen=set()
with zipfile.ZipFile(out,"w",zipfile.ZIP_DEFLATED) as z:
 def add(n,b):
  if n not in seen: z.writestr(n,b);seen.add(n)
 add("META-INF/MANIFEST.MF",b"Manifest-Version: 1.0\r\nMain-Class: App\r\n\r\n")
 for f in glob.glob("lib/*.jar"):
  if pathlib.Path(f).name.startswith("h2-"): continue
  with zipfile.ZipFile(f) as d:
   for n in d.namelist():
    if n.endswith("/") or n=="META-INF/MANIFEST.MF" or n.endswith(("module-info.class",".SF",".RSA",".DSA")) or n.startswith("META-INF/versions/"):continue
    if n.startswith("META-INF/") and any(x in n.upper() for x in ["LICENSE","NOTICE","DEPENDENCIES"]):
     add("META-INF/third-party/"+pathlib.Path(f).stem+"/"+n.split("/")[-1],d.read(n))
    else:add(n,d.read(n))
 for root in ["build/classes","src/main/resources"]:
  for p in pathlib.Path(root).rglob("*"):
   if p.is_file():add(str(p.relative_to(root)),p.read_bytes())
print(out)

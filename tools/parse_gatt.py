import sys, json

PATH = sys.argv[1] if len(sys.argv) > 1 else "gatt.json"
d = json.load(open(PATH, encoding="utf-8"))
PROPS = {1: "broadcast", 2: "read", 4: "write_nr", 8: "write", 16: "notify", 32: "indicate", 64: "signed"}

print("устройство:", d.get("name"), d.get("mac"))
if d.get("error"):
    print("ОШИБКА:", d["error"])
for sv in d.get("services", []):
    print("\nSERVICE", sv["uuid"])
    for ch in sv["chars"]:
        names = [v for k, v in PROPS.items() if ch["props"] & k]
        print("    ", ch["uuid"], "props=", ch["props"], names)

import os, json, hashlib, zipfile
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

KEY = b"0123456789abcdef0123456789abcdef"
key_id = hashlib.sha256(KEY).hexdigest()[:16]

# Buradaki baseUrl adresini harici API / köprü sunucunuzun adresiyle değiştirebilirsiniz
config_data = {
    "baseUrl": "http://127.0.0.1:8080",
    "secret": ""
}
plaintext = json.dumps(config_data).encode("utf-8")

nonce = os.urandom(12)
aesgcm = AESGCM(KEY)
ciphertext = aesgcm.encrypt(nonce, plaintext, b"config.json")
encrypted_config = b"LWP2" + nonce + ciphertext

manifest_data = {
    "id": "custom-deezer-api",
    "name": "Özel Deezer / Harici API",
    "version": "1.0.0",
    "versionCode": 1,
    "description": "Kendi özel API yapılandırma paketi",
    "author": "Ben",
    "entryPoint": "config.json",
    "targetApi": 1,
    "capabilities": ["playback", "config", "lossless"],
    "encrypted": True,
    "enc": {
        "alg": "AES-256-GCM",
        "format": "LWP2",
        "files": ["config.json"],
        "keyId": key_id,
        "bridge": 0
    }
}

out_path = os.path.expanduser("~/storage/downloads/ozel_api.lwp")
os.makedirs(os.path.dirname(out_path), exist_ok=True)
with zipfile.ZipFile(out_path, "w", zipfile.ZIP_DEFLATED) as zf:
    zf.writestr("manifest.json", json.dumps(manifest_data, indent=2))
    zf.writestr("config.json", encrypted_config)

print("BASARILI! Paket olusturuldu:", out_path)
print("Key ID:", key_id)

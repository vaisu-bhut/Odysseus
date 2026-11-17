"""Makes the tokens for the real (AWS) notes service.

    python tools/new_tokens.py

Prints each token once and writes terraform/tokens.auto.tfvars with only their hashes. The tokens
themselves are not saved anywhere by this script, and AWS only ever sees the hashes.

    phone     writes notes and recordings, and reads them back to restore   -> the Notes app
    desktop   reads notes and plays recordings                               -> Calm Inbox on the PC
"""

import hashlib
import json
import os
import secrets

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "terraform", "tokens.auto.tfvars")

devices = {
    "phone": ["write", "read"],
    "desktop": ["read"],
}

plain = {name: secrets.token_urlsafe(32) for name in devices}
hashes = {hashlib.sha256(plain[n].encode()).hexdigest(): {"device": n, "scopes": s} for n, s in devices.items()}

with open(OUT, "w", encoding="utf-8") as f:
    f.write("# Written by tools/new_tokens.py. Only hashes, never the tokens. Do not commit.\n")
    f.write("tokens_json = " + json.dumps(json.dumps(hashes)) + "\n")

print("Phone token   :", plain["phone"])
print("Desktop token :", plain["desktop"])
print()
print("Save these now; they are not stored anywhere. Hashes written to", os.path.normpath(OUT))
print("Running this again makes new tokens; apply terraform again and update the phone and the PC.")

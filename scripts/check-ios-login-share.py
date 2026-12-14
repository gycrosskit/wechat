"""发布前逐个检查两组 iOS KLIB，防止误用完整源集或空制品。"""
from pathlib import Path
import sys
import zipfile


def check_klib(path, module):
    required = (b"WechatClient", b"authorize", b"shareImage", b"shareWebPage") if module == "core" else (
        b"WechatModule", b"awaitSubmission", b"shareImageBase64", b"authorize"
    )
    forbidden = (b"merchant", b"transfer", b"withdraw", "提现".encode(), "转账".encode())
    with zipfile.ZipFile(path) as archive:
        contents = b"\0".join(archive.read(name) for name in archive.namelist())
    missing = [name for name in required if name not in contents]
    lower = contents.lower()
    found = [name for name in forbidden if name in lower]
    if found or missing:
        raise ValueError(f"{path.name}: forbidden={found}, missing={missing}")
    print(f"Login/share API verified: {path.name}")


if __name__ == "__main__":
    root = Path(sys.argv[1]) / "com/github/gycrosskit/wechat"
    version = sys.argv[2]
    for module in ("core", "kuikly"):
        for target in ("iosarm64", "iossimulatorarm64", "iosx64"):
            artifact = f"wechat-{module}-{target}"
            check_klib(root / artifact / version / f"{artifact}-{version}.klib", module)

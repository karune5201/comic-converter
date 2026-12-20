# 签名密钥（更新必须沿用同一把）

App 升级能不能「覆盖安装」只取决于签名证书是否一致：证书一变，Android 会拒绝
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能先卸载（连带清掉 App 数据）。

从 v2.6 起，发布密钥固定放在 `signing/comicconv-release.jks`，并被仓库跟踪。
`build.sh` 默认就用这把钥匙，不再每次构建现场生成随机密钥。
**删掉它 = 以后所有更新都必须卸载重装**，请不要再移动或重命名。

| 项 | 值 |
|---|---|
| 文件 | `signing/comicconv-release.jks`（PKCS12） |
| 别名 | `comicconv` |
| storepass / keypass | `comicconv`（可用环境变量覆盖，见下） |
| 证书 DN | `CN=ComicConv, O=Manga, C=CN` |
| 证书 SHA-256 | `74:80:9E:72:02:60:FA:EA:58:39:44:57:E6:79:29:79:48:9C:B4:63:61:44:7C:C4:FD:53:3E:A3:80:C2:FC:7F` |

指纹同时写在 `signing/fingerprint.txt`，`build.sh` 构建完会比对，不一致会告警。

> **注意**：本仓库是公开的，这把密钥也随之公开。公开的签名密钥意味着别人可以签出
> 同签名、能覆盖安装的包。自用/内部传播无碍；如果你在意，请改用私有仓库，或换成
> 自己的发布密钥（见下）。

## 关于旧版本（v2.5 及以前）

v2.5 及以前的 Release 用的是另一把密钥（`O=DSH`，SHA-256
`1d:6b:9f:a7:ce:18:7b:4d:cd:f9:8c:01:3f:dc:f9:08:35:44:57:d6:82:33:fa:28:e2:9d:dc:98:60:ed:15:b8`），
那把密钥从未入库，已经找不回来了。所以从旧版升级到 v2.6 **必须卸载一次**；
从 v2.6 起后续更新都能直接覆盖安装。

## 覆盖安装

- 用本仓库脚本构建 → 同一把钥匙 → `adb install -r dist/ComicConv.apk` 直接升级，不需要卸载；
- 想换成自己的发布密钥：`CC_KEYSTORE=/path/release.jks CC_STOREPASS=... CC_KEYPASS=... CC_ALIAS=... ./build.sh`，
  换钥匙后**必须卸载一次**旧版本，之后又能连续覆盖升级（新指纹请写进 `signing/fingerprint.txt`）。

## 自建密钥（可选）

```bash
keytool -genkeypair -v -keystore signing/comicconv-release.jks \
  -storepass comicconv -keypass comicconv -alias comicconv \
  -keyalg RSA -keysize 2048 -validity 10950 -dname "CN=ComicConv, O=Manga, C=CN"
```

`--validity 10950`（约 30 年）是为了避免证书过期导致以后装不上；Android 只校验
证书一致性，不校验自签名证书的签发者。

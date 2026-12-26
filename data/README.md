# 哔哩NP 本地数据仓库

> 装扮库 / 收藏集 / 卡面的**全量本地数据源**，随抓随更，索引由实体生成。

```
data/
  README.md                 本文件
  MANIFEST.json             版本 / 条目数 / 媒体体积 / 索引校验和
  schema/skin.json          装扮实体字段定义
  schema/dcard.json         收藏集实体字段定义
  skins/index.json          装扮轻量索引（列表页只读这份）
  skins/entries/<id>.json   装扮实体（一条一个文件）
  skins/covers/             装扮封面（媒体，不进 git）
  skins/assets/<id>/        装扮资源文件（媒体，不进 git）
  skins/pkg/<id>.zip        装扮整包（媒体，不进 git）
  dcards/index.json         收藏集轻量索引
  dcards/entries/<id>.json  收藏集实体（含卡面 + 签名视频 + 权益）
  dcards/covers/            收藏集封面（媒体，不进 git）
  dcards/cards/<act>/       卡面静态图（媒体，不进 git）
  dcards/videos/<act>/      卡面动图（媒体，不进 git）
  _journal/                 抓取断点（可删，不进版本库）
  dist/                     导出产物（不进版本库）
```

## git 里存什么

**只存元数据 + 索引 + 脚本；媒体本体不入库。**

实测：元数据 4969 文件 / 54.81 MB（最大单文件 1.4 MB），
媒体 223.71 GB / 108814 文件（其中 41 个 >100 MiB，最大 252 MB）。

GitHub 硬规则：单文件 >100 MiB 直接拒（>50 MiB 告警），
仓库建议 <1 GB，LFS 免费只有 10 GiB。
⇒ 六个媒体目录已写进 `data/.gitignore`，靠 `fetch-media` 复现。

提交前检查暂存区，确认媒体目录没有进入 Git：

```powershell
git diff --cached --name-only | Select-String '^data/(skins|dcards)/'
```

媒体目录已由 `data/.gitignore` 排除，靠 `fetch-media` 复现。

要连媒体一起版本化（LFS / 自建 / 对象存储）的取舍见
`docs/2026-12-06_Git仓库与媒体存储.md`，模板是 `data/.gitattributes.lfs-example`。


## 唯一真相 = entries，索引是派生的

`*/index.json` **一律由 `build` 从 `*/entries/**` 重建**。
手改索引会在下次 `build` 被覆盖 —— 要改数据就改实体文件。

这样做的原因：

- 一条一变，diff 干净，review 时只看那一个文件；
- 抓取中断不会毁掉整份索引；
- 新增/下架/空壳可以分别统计（`status` 字段）；
- 可以按 `verifiedAt` 做增量，不用全量重跑。

## 命令

```bat
:: 抓取（断点续跑，中断后重跑同一条命令即可）
python tools/npdata.py fetch-skins
python tools/npdata.py fetch-dcards

:: 媒体本体
python tools/npdata.py fetch-media                  :: 封面 + 装扮资源 + 整包 + 卡面图 + 动图
python tools/npdata.py fetch-media --what assets     :: 只补装扮资源文件
python tools/npdata.py fetch-media --what videos     :: 只补卡面动图
python tools/npdata.py refresh-signed                :: 刷新过期签名（改完接着下 assets）

:: 只试跑前 N 条
python tools/npdata.py fetch-skins --probe 20

:: 从实体重建索引 + MANIFEST（改完实体必须跑）
python tools/npdata.py build

:: 就地修复派生字段（hasPkg 等），不联网
python tools/npdata.py repair

:: 校验索引与 MANIFEST 是否一致（仅元数据，不遍历媒体文件）
python tools/npdata.py verify

:: 注意：历史文档提到的 npdata_verify_media.py 当前未随仓库提供，
:: 不能用它作为可执行命令；媒体魔数/悬空引用体检工具待补。

:: 统计（含媒体体积）
python tools/npdata.py stats

:: ---- properties（主题资源）三步走 ----

:: 1) 先吃现成的：把旧 assets/_scratch 里 np-skin-index.json 的 properties
::    合并进仓库（不联网，秒级）。第一次建仓库跑这个就够。
python tools/npdata.py import-props

:: 2) 剩下的（skin.db 之后新上架的条目）再走网络补
python tools/npdata.py enrich-skins

:: 3) 把仓库压成模块用的产物到 data/dist/
python tools/npdata.py export

:: 4) 推到设备的宿主私有目录（adb）
python tools/npdata.py push --adb "D:\Android\Sdk\platform-tools\adb.exe"

:: ---- 媒体本体（图片 / 动图）全量下载 ----

:: 一次全下（默认 skins,covers,cards,videos）
python tools/npdata.py fetch-media --workers 32

:: 只下某几类
python tools/npdata.py fetch-media --what skins,covers
python tools/npdata.py fetch-media --what cards
python tools/npdata.py fetch-media --what videos

:: 试跑
python tools/npdata.py fetch-media --probe 6
```

PowerShell 里中文日志乱码时先设 `$env:PYTHONIOENCODING="utf-8"`。

> `verify` 在抓取**进行中**跑会报 `COUNT ... entries=N manifest=M` ——
> 那是这期间新写入了实体，不是数据坏了。等抓完再跑一次即可。

## 媒体本体

`fetch-media` 把封面、**装扮资源包**、卡面图、动图**全量下载到仓库本地**：

```
data/skins/covers/<id>.<ext>                   装扮封面      3282 张  ·  0.95 GB
data/skins/assets/<id>/<key>.<ext>             装扮资源文件 59439 个  ·  6.08 GB
data/skins/pkg/<id>.zip                        装扮整包      3279 个  ·  4.65 GB
data/dcards/covers/<id>.<ext>                  收藏集封面    1679 张  ·  2.13 GB
data/dcards/cards/<actId>/<cardTypeId>.<ext>   卡面静态图   25731 张  · 57.61 GB
data/dcards/videos/<actId>/<cardTypeId>.mp4    卡面动图     10437 个 ·152.24 GB
                                                 合计 103847 文件 · 223.65 GB
```

| 实体字段 | 指向 | 覆盖 |
| --- | --- | --- |
| `skins[].coverLocal` | `skins/covers/…` | 3282 / 3282 |
| `skins[].assetLocal{key:path}` | `skins/assets/<id>/…` | 59439 / 59439 |
| `skins[].pkgLocal` | `skins/pkg/<id>.zip` | 3279 / 3279 |
| `dcards[].coverLocal` | `dcards/covers/…` | 1679 / 1679 |
| `cards[].imageLocal` | `dcards/cards/…` | 25731 / 25731 |
| `cards[].videoLocal` | `dcards/videos/…` | 10437 / 10437 |

`skins/index.json` 里另有 `thumb` / `dir` / `assets` / `pkg` 四个便捷字段，
按索引直接就能定位本地文件，不用自己拼路径。

### 装扮资源都包含什么

`properties` 里的每个 http 值都会落地，一条装扮典型内容：

```
head_bg.png  head_tab_bg.png  head_myself_bg.png  head_myself_squared_bg.jpg
side_bg.png  side_bg_bottom.png  tail_bg.png  image_cover.jpg  image_preview.jpg
tail_icon_main.png  tail_icon_channel.png  tail_icon_dynamic.png  tail_icon_shop.png
tail_icon_myself.png  tail_icon_selected_*.png  tail_icon_pub_btn_bg.png
head_myself_mp4_bg.mp4（动图背景，480 条）
```

外加 `pkg/<id>.zip` 整包（官方资源包，解压后是同一批资源的原始版本）。

### 码率与占位图

- 动图**默认下最高码率版**（`video_list_download`，平均 15MB/个，实测最大 24MB）；
  只有显式加 `--play-version` 才用播放版（平均 3.7MB，明显降质）。
- `head_tab_bg` 有大量 **124 字节的 1×1 占位 PNG**（官方自己就这么发的）。
  最小文件阈值定在 32 字节，不要抬高 —— 抬到 256 会一次丢掉 2842 个。

### 踩过的坑（都留在代码注释里）

| 现象 | 原因 | 结论 |
| --- | --- | --- |
| 32/48 并发只跑到 3.6 MB/s，堆出 200+ 个 `.tmp` | 并发过高被 CDN 限流，慢文件把 worker 卡住反复重试 | **8 并发最优**（9～10 MB/s）；超时 45s→20s、重试 3→2 |
| 按 act 串行下（act 内 for 循环）只有 0.79 个/秒 | 内层串行，32 act 并行也吃不满带宽 | 改**两级队列**：8 producer 拿签名、N downloader 并发下 |
| 跑完仍缺 900 多个动图 | 下载耗时超过签名 2 小时有效期 | 再跑一次 `fetch-media --what videos` 补漏 |
| 缺 2842 个 `head_tab_bg` | 它们只有 124 字节，被 256 字节阈值当失败丢掉 | 阈值降到 32 |
| 缺 226 个 `head_myself_mp4_bg`（403） | 签名在 `suit_items.skin[0].properties` 里，顶层 `properties` 抓不到，刷新时漏了 | 递归扫所有 `properties`；`refresh-signed` 重拉后清 `assetLocal` 再下 |

⚠️ 带签名的资源（`head_myself_mp4_bg` 等 `bilivideo.com/...?upsig=...`）
**2 小时后必然过期**。仓库里存的是快照；要长期可播，先
`refresh-signed` 再 `fetch-media --what assets`。

### 续跑

已下过的文件按 `coverLocal` / `assetLocal` / `pkgLocal` / `imageLocal` / `videoLocal`
跳过；中断后重跑同一条命令即可。`.tmp` 是未完成的下载，下次启动会自动清理。

### 完整性体检（当前状态）

`npdata_verify_media.py` 在当前仓库中缺失，以下历史命令**不可直接执行**：

```bat
:: 缺失脚本，勿运行；待补回并审计后再启用
:: python tools/npdata_verify_media.py
```

`python tools/npdata.py verify` 只校验实体、索引与 `MANIFEST.json` 的元数据一致性，不证明本地媒体文件存在、非空或魔数正确。下图为历史快照，不能当作当前验收结果；当前媒体完整性状态**待确认**。

```text
唯一引用    : 103842
已核内容    : 103842   类型分布 {jpg:16847, zip:3279, png:72732, mp4:10915, image-as-zlib:69}
悬空/空文件 : 0
内容不合法  : 0
tmp 残留    : 0
== 结论: 齐了 ==
```

三种「看起来像坏、其实正常」的情况，脚本都已正确处理，不要改回去：

| 现象 | 真相 |
| --- | --- |
| `xxx.png` 里是 `\xff\xd8\xff JFIF` | 官方 PNG 地址实际返回 JPEG。**按内容判，不按扩展名** |
| `.png` 里是 `78 9c` | zlib 压缩流，解压后才是图。69 个 |
| `.bin` | zlib/gzip 容器或直接是图。按容器魔数判合法 |



## 产物（`data/dist/`，不进版本库）

| 文件 | 大小 | 谁用 |
| --- | --- | --- |
| `np-skin-index.json` | ~8.5MB | `SkinIndex.all()`：`[{id,name,p}]`，完整 properties 能直接构造 Garb 主题 |
| `np-mall-index.json` | ~0.2MB | 在线目录预置兜底：`[{id,name}]` |

**不塞进 `assets/`**：8MB 级文件会把 APK 撑大，且每改一次数据就要重打包。
`push` 推到 `/sdcard/Android/data/tv.danmaku.bili/files/`，
宿主读自己目录不需要任何存储权限。



## 数据来源

| 数据 | 接口 | 说明 |
| --- | --- | --- |
| 装扮目录 | `GET /x/garb/v2/mall/partition/item/list?part_id=6&sort_type=1\|2&pn=` | 两档排序取并集 |
| 装扮详情 | `GET /x/garb/v2/mall/suit/detail?item_id=<id>` | 判空壳、取封面与部件 |
| 收藏集目录 | `GET /x/garb/v2/mall/partition/item/list?part_id=6&sort_type=0&offset_info=<游标>` | `pn` 对它无效，必须用游标 |
| 收藏集卡面 | `GET /x/vas/dlc_act/lottery_home_detail?act_id=<a>&lottery_id=<l>` | **签名 mp4 地址就在这里** |

### 抓取口径（都是踩过的坑）

1. **目录必须扫完**：`sort_type=1/2` 都要扫；分页中间会出现空页
   （实测 `sort_type=2` 第 82/83 页为空、84 页有数据）→ 连续 8 个空页才停。
2. **空壳只能靠详情判定**：`suit/detail` 返回 `code=0` 但 `data={}` 就是空壳，
   点进去什么都没有。索引里不写这种 id。
3. **412 期间的「空」是假的**：命中 `-412` 后服务器会返回
   `code=0, data={}`，不复核就会把有内容的条目误判成空壳 → 空结果必须退避复核。
4. **收藏集卡面**走 `lottery_home_detail`，`lottery/detail(/v2)` 的
   `animation_video_urls` 恒为 `null`（详见
   `docs/2026-12-05_卡面动图签名地址_逆向结论.md`）。

### 风控

- 三个域名同构，轮询分摊：`api.bilibili.com` / `api.bilibili.cn` / `api.biliapi.net`；
- 装扮详情 2 线程 + 0.55s 间隔；收藏集 3 线程 + 0.35s；
- 单域命中 412 → 该域冷却 120s 并把间隔放大 1.6 倍；
- 失败**不写 journal**，下次重跑会自动补。

## 字段

### `skins/entries/<id>.json`

```json
{
  "id": 40834,
  "name": "偶像梦幻祭2-二周年庆",
  "kind": "suit",
  "cover": "https://i0.hdslb.com/...",
  "parts": ["card", "skin"],
  "hasPkg": true,
  "saleTimeEnd": 0,
  "verifiedAt": 1764867000000
}
```

| 字段 | 说明 |
| --- | --- |
| `kind` | `suit`（整套）/ `single`（单件） |
| `parts` | `suit_items` 的键，用于筛选 |
| `hasPkg` | `package_url` 是否存在（决定能否取资源包） |
| `verifiedAt` | 本条的核验时间（毫秒），增量更新的依据 |

### `dcards/entries/<id>.json`

```json
{
  "id": 114899,
  "name": "初音未来演出集",
  "lotteryId": 114900,
  "lotteryName": "未来有你梦境乐园",
  "cover": "https://i0.hdslb.com/...",
  "sold": "已售 2.2 万+份",
  "status": "ok",
  "totalBookCnt": 1177,
  "cardCount": 14,
  "videoCount": 2,
  "cards": [
    {
      "cardTypeId": 1793082831002,
      "name": "乐园之心",
      "image": "https://i0.hdslb.com/...png",
      "scarcity": 40,
      "isMute": false,
      "width": 1242,
      "height": 1863,
      "videos": ["https://upos-...mp4?e=...&deadline=...&upsig=..."],
      "videoDownloads": ["..."]
    }
  ],
  "rights": [
    { "rightsType": 1, "resource": "{\"background\":\"...\"}" }
  ],
  "verifiedAt": 1764867000000
}
```

| 字段 | 说明 |
| --- | --- |
| `status` | `ok` / `empty`（接口正常但没卡）/ `no_lottery`（`lottery_id=0`，点开必 -400） |
| `cards[].scarcity` | 40 大隐藏（典藏）/ 30 小隐藏 / 1..29 普通 |
| `cards[].videos` | **签名 mp4**，约 2 小时有效；`_journal` 抓的那一刻的时效快照 |
| `cards[].videoDownloads` | 下载专用地址 |
| `rights[].rightsType` | 1 空间头图 / 2 头像 / 3,4,6,7 其它展示位 / 5 大会员专属 |

> ⚠️ `videos` 里的 `deadline` 会过期。**这份数据用于「有哪些动图、结构长什么样」，
> 不是长期可播地址**。要播放/下载时重新调一次 `lottery_home_detail` 拿新的。

## 与模块的关系

| 模块侧 | 消费哪份 |
| --- | --- |
| 本地装扮库列表 | `skins/index.json`（构建时压成 `assets/np-skin-index.json`） |
| 收藏集卡面列表 | `dcards/index.json` |
| 卡面应用/保存 | 运行期实时调 `lottery_home_detail`（签名有时效，不能用仓库快照） |

## 维护清单

- [ ] 新增字段 → 同步改 `schema/*.json` + 本文件 + `npdata.py`
- [ ] 改字段语义 → 升 `SCHEMA_*`，`MANIFEST.schema` 会跟着变
- [ ] 删条目 → 删 `entries/<id>.json`，然后 `build`
- [ ] 每轮抓完 → `build` → `verify`

# 列车轨迹（TrainTrack）

一个自己用的 Android 行程记录 App：**记录火车 / 汽车 / 飞机的真实轨迹、速度、停站**，把轨迹画在真实地图上，底图可以提前下到手机里离线看。全程本机运行，不联网上传任何行程。

- 包名：`com.doubao.traintrack`
- 适配：Android 8.0（API 26）及以上，目标 API 34，无需 ROOT
- 形态：单 APK，纯 Java，**不用 Gradle**，一个 `build.ps1` 直调 aapt2 / javac / d8 / zipalign / apksigner 出包
- 体积：约 0.16–0.63 MB
- 版本归档：`releases/` 里从 1.0 到 1.11.7 的安装包，`releases/src/` 是对应版本的源码压缩包（1.9.6–1.9.8 三版未收录，1.11.1–1.11.3 的功能已并入 1.11.4，原因见文末「版本」）

最新测试版 [1.11.7 APK](releases/TrainTrack-1.11.7.apk) · [源码](releases/src/TrainTrack-src-1.11.7.zip)

## 1.11.7 使用说明

- 从旧版直接覆盖安装，保留原有行程和离线地图。自行构建的 APK 需要沿用原签名。
- 启动只创建仪表盘。设置页的「首屏布局」统计 Activity 创建到首次准备绘制的时间，不包含系统冷启动全过程。
- 离线页或设置页首次打开时在后台统计文件。统计包含注记字节，张数只计底图。可手动重新统计。按区域清理前先在地图页选好视野，边缘未完全落入视野的瓦片会保留。
- 系统重新拉起录制服务时，若最后保存的记录在 30 分钟内，尝试继续。未自动恢复时点「开始」可选择续录或开新行程。强行停止或系统禁止后台定位时无法补回缺失的实际位置。
- 历史详情区分定位与推算里程。CSV 保留原始点，另列录制版本、原始方式、导出版本及统计算法版本。缺少录制元数据的旧行程标为未知。
- 这是测试版，已完成桌面回归测试。不同手机的启动时间、后台存活和实际定位仍需真机验证。

## 功能

**记录**
- 前台服务常驻记录，走 `FusedLocation`/`LocationManager`，定位点带精度过滤、跳点识别、断档重锚
- 三连跳不在原轨迹上硬连，改成"断档 + 重新锚定"，避免画出一条没走过的直线
- 隧道 / 山区丢星超过 5 秒且不超过 180 秒时，仅对速度和位移相符的移动区间按约 2 秒间隔线性补点，补点在地图上用灰色虚线标出来，不冒充真实轨迹
- 停站自动判定：位移窗口（火车 90 秒 / 80 米，汽车 30 秒 / 60 米）内一直在原地即记一次停站，走出阈值算发车
- 8 km/h 以下不再一律显示 0：拿前后各 8 秒的位移折一个速度补上（2.5–12 km/h 且高于当前帧时生效），停站判定仍按"不动"算
- 断档写在屏幕上：录制中显示 `断档 N 段 约 X.X km 未记`，公里数是断档两端直连距离的累加；断档中间按匀速补点（虚线），不冒充真实轨迹
- 结束要二次确认，确认框顺手把"最后一次定位在 N 秒前"说出来；确认后立刻跳「本次行程」
- 站台上走动不再把一次停站记成两次（同位置 350 米内、发车→再停 ≤300 秒并成一条）
- **悬浮小窗**：切到桌面或别的 App 也能看到当前车速与状态（在记 / 在记·断档 N 段 / 无定位 N 秒），可拖动、点回 App；回到 App 自动收起，结束记录自动消失。只显示、不额外定位、不联网

**速度**
- 速度不直接用 GPS 报的瞬时值：逐帧位移速度在 ±7 秒窗口里取**中值**，再正反两遍低通 + 三点加权。单帧飘出去几百米也进不了曲线
- 最高速需至少四次观测、跨度至少三秒，分段峰与总峰走同一条口径，不会出现"顶部 220、分段 304"这种自相矛盾
- 最高速封顶：火车及汽车 350 km/h、飞机 1150 km/h，补点帧与重锚帧不参与峰值
- 表盘按车速自动升档 160 → 250 → 350 → 420 → 520

**地图**
- 自绘瓦片地图（高德矢量 / 卫星），支持拖动、双指缩放、跟随
- 镜头只在蓝点快出屏时才跟（屏幕中间的框里随便晃都不动），定位噪声不会把整张图推着走；框多大、每帧最多滑多远、跟随用哪一级缩放，三个数都在设置页可调
- 整条轨迹按像素抽稀后用中点二次曲线画顺，最近走过的一段高亮
- **停站标点**：选了「火车」，停站就判定为**车站**（蓝点）；附近没有站点（汽车模式 / 未标注）判定为**中途停车**（橙点）。点一下弹卡片：几点到、停了多久、几点开。录制中实时打点，打开历史详情同样能看到，在历史里改出行方式会立刻重判
- **离线车站库**：APK 内自带 3,493 个客运站点（OpenStreetMap `railway=station` 节点 × 12306 站名表筛选，© OpenStreetMap contributors / ODbL），0.05° 网格索引，停车时 350 米内最近的站直接起名「信阳站」，不联网、不上传坐标；库外才退回联网取地名，仍可关掉改成"只记地名"

**历史与导出**
- 历史列表一次性重算回写统计值；卡片右上角筹码标「火车 / 汽车 / 飞机 / 标方式」，长按有菜单（设方式、重命名、删除）
- 详情页：统计卡、全程轨迹、速度曲线、区间速度（5 分钟分段，带合计）、停站列表（到站 / 停留 / 发车 + 站位判定）
- 分享长图高度随内容长，除地图与曲线外，另带「车站到发」（到 / 发 / 停留）与「区间速度」（时段 / 里程 / 均·峰）两张表
- 导出 GPX、CSV（CSV 导库里原始点，不做清洗，方便自己复核算法）、分享长图

## 目录

```
app/                      App 源码（Android 工程，无 Gradle）
  src/main/java/com/doubao/traintrack/   22 个类，见下
  src/main/res/                          布局与图标
build.ps1                 构建脚本（Windows + JDK17 + build-tools 34）
tools/harness/            离线复核工具：拿 CSV 跑线上同一份 TrackStats
  StatsRegression.java    合成轨迹回归测试，不需要导入任何行程
  TT.java                 控制台自检：里程 / 最高速 / 曲线抖动
  Curve.java              CSV → PNG，按 App 同一套窗口算法画曲线
  Diag.java               静止段统计
  Dump.java               指定下标区间逐点打印
tools/gen_sample.py       生成"模拟行程"CSV（示例数据都由它产生）
tools/mkbad*.py           在真实/模拟数据里注入坏点、瞬移、丢星，验证抗噪
sample-data/              模拟行程 CSV（虚构坐标，不是任何人的真实行程）
releases/                 1.0 → 1.10.0 各版本 APK
releases/src/             各版本源码压缩包
```

主要类：`RecordService`（录制与停站判定）、`TrackStats`（清洗、补点、速度、分段、停站）、`MapTileView`（自绘地图）、`SpeedChartView`（速度曲线）、`TrackDb`（SQLite）、`HistoryActivity` / `TripDetailActivity` / `MainActivity`（界面）、`ExportUtil` / `ShareCard`（导出与分享长图）、`GeoName`（逆地理）、`TileLoader` / `OfflineService` / `OfflineTiles`（在线与离线底图）。

## 构建

需要 Windows + JDK 17 + Android build-tools 34（aapt2 / d8 / zipalign / apksigner）。设置 JAVA_HOME 和 ANDROID_HOME，分别指向 JDK 和 Android SDK。安装 Android 34 平台。通过环境变量 TT_SIGN_PASS 提供本地签名密码，后续构建沿用同一密钥和密码。

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

产物在 `dist\TrainTrack-<版本>.apk`。签名为项目自签（`keystore/traintrack.jks` 自行生成），装的时候允许「未知来源」即可，同签名可覆盖升级。

## 离线复核

```powershell
# 编译复核工具（要带上 Model.java、TrackStats.java 一起编）
javac -encoding UTF-8 -d tools\out app\src\main\java\com\doubao\traintrack\Model.java `
      app\src\main\java\com\doubao\traintrack\TrackStats.java tools\harness\com\doubao\traintrack\TT.java

# 跑一遍
java -Dfile.encoding=UTF-8 -cp tools\out com.doubao.traintrack.TT sample-data\sample_car_bad.csv
```

`sample-data/sample_car_bad.csv` 是故意做坏的样本：每 400 帧插一帧"1 秒飘 300 米"的坏点，再挖掉 90 秒丢星。跑出来最高速仍是 95 km/h，相邻帧跳变超 20 km/h 的帧为 0，说明抗噪没被这些坏点带偏。

## 关于数据

- 仓库里**没有任何真实行程数据**。`sample-data/` 的三份 CSV 由 `tools/gen_sample.py` 生成，坐标是一条虚构走廊（30.5N 110.5E 一带），和任何人的实际出行无关
- App 的行程、轨迹点、停站、站名全部存在手机本地 SQLite（`/data/data/com.doubao.traintrack/databases/traintrack.db`），不上传
- 逆地理只用无 key 的公开接口取「市 + 区县 + 最近道路」，不涉及账号
- 仓库里的安装包用的是中性图标重打的版本，与应用作者本机自用的包功能一致

## 合成轨迹自检

在仓库根目录中用 JDK 17 和 PowerShell 执行以下命令，验证不同采样率、速度、断星、历史补点、停站与分段统计。

```powershell
$src = 'app/src/main/java/com/doubao/traintrack'
$test = 'tools/harness/com/doubao/traintrack'
javac -encoding UTF-8 -d build/tests "$src/Model.java" "$src/TrackStats.java" "$test/StatsRegression.java"
java -cp build/tests com.doubao.traintrack.StatsRegression
```

## 已知限制

- 离线站库只有客运站（3,493 个），货运站 / 乘降所 / 小站可能查不到，查不到时仍按联网地名或手动起名
- 库缺哈尔滨西等少数 44°N 以北站点（数据源多次超时未补齐）
- 长期静止（例如一次停 40 分钟）会在速度曲线上留下真实的谷，这不是算法抖动
- 底图来自公开瓦片服务，量大时可能被限速；离线页可以提前把线路上的一片下到本地

## 版本

已收录 1.0 → 1.9.5、1.9.9 → 1.11.7 的安装包与源码包，逐版变更见 [CHANGELOG.md](CHANGELOG.md)。

1.9.6–1.9.8 三版**未收录**：这三版把一张作者自己拍的照片做成了应用图标，原包不宜公开，对应源码包也一并略去。这三版的改动在 CHANGELOG 里都有记录，其后的 1.9.9 是基于它们继续修的，用 1.9.9 即可。

1.11.1–1.11.3 三版**未单独收录**：这三版是在三趟真车数据上边跑边修的过渡版本，改动已全部并入 1.11.4，直接用 1.11.4 即可。

仓库里的 1.9.9 之后的包都是**中性图标重打版**：换掉了自用包里的照片图标再重新签名，功能与自用包一致，只是图标与体积不同（1.11.4 重打后 169,399 字节，自用包 632,247 字节）。





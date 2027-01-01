# RTSP Camera HTTP API

适用于 Android 和 iOS。PC 通过 `http://<手机局域网 IPv4>:9124` 控制每台手机。HTTP 端口与 RTSP 端口独立，视频地址以手机显示的 RTSP 地址为准。

**仅在可信的隔离局域网使用。** 相机启动控制服务时会显示提示，服务随即接受请求，无需确认。HTTP 使用明文，无需配对、密码或签名。[可访问该端口的局域网设备](#局域网直连)都能查看取景、录制状态和存储容量，启停推流和录制，更改镜头、画面及校时设置。请勿将 9124 端口映射到公网。

## 快速接入

打开 App，允许相机和本地网络访问，保持应用在前台。将下方地址换成手机的局域网地址。在电脑上执行这两条只读请求，无需先拉流。

```sh
IP=192.168.1.50
base="http://$IP:9124/v1"
curl --http1.1 -fsS "$base/camera"
curl --http1.1 -fsS "$base/status"
```

两次响应的 `cameraID` 应相同。多机控制时用它识别设备。手机有多个网络地址时，选择 PC 可达的那个地址。

| 方法和路径 | 用途 | 成功状态码 |
| --- | --- | --- |
| [GET /v1/preflight](#开拍预检和双流诊断) | 预检和诊断 | 200 |
| [GET /v1/capabilities](#一次查询所有镜头能力) | 一次获取设备与全部镜头的格式和控制能力 | 200 或 304 |
| [GET /v1/recording](#查询录制状态) | 查询控制方式、目录、分段、录制状态、保存结果及可用容量 | 200 |
| [PUT /v1/recording](#开始和停止录制) | 设置分段或远程启停 MP4 录制 | 200 或 202 |
| [GET /v1/stream](#查询推流状态) | 查询推流状态、设置和可用格式 | 200 |
| [PUT /v1/stream](#写入推流设置) | 单独启停推流、切换配置模式或批量修改视频参数 | 200 或 202 |
| [GET /v1/camera](ios/SYNC.md#get-v1camera) | 查询镜头、控制范围、就绪状态和当前设置 | 200 |
| [PUT /v1/camera](ios/SYNC.md#put-v1camera) | 每次写入一项相机设置 | 202 |
| [GET /v1/director](#控制台状态) | 查询取景参数、电量、热状态及录制性能 | 200 |
| [PUT /v1/director](#控制台状态) | 调整一个图像参数或[预约同步开录](#同步开录) | 202 |
| [GET /v1/preview](#控制台取景) | 获取最新取景缩略图 | 200 |
| [GET /v1/probe](#同步开录) | 读取机位单调时钟 | 200 |
| [GET /v1/status](#校时状态) | 获取设备标识、时间源和校时质量 | 200 |
| [PUT /v1/ntp](#设置时间源) | 设置或停用 NTP，配置会保存 | 202 新时间源，200 配置未变或已停用 |
| [POST /v1/sync](#设置时间源) | 立即触发一次 NTP 采样，不带请求体 | 202 |
| [PUT /v1/time](#单次对时) | 设置 App 的采集时间基准，不修改系统时间 | 200 |

使用 HTTP/1.1 和表中完整路径。PUT 使用 JSON 对象，必须有一个 `Content-Length`，正文最多 512 字节，不支持分块传输。下方 curl 示例会自动计算正文长度。写入成功时响应体为 `{}`，请检查 HTTP 状态码。

## 开拍预检和双流诊断

两端相机的「状态与监控 → 拍摄预检与双流状态」能查看本机状态。多机控制台用顶部 ✓ 一次检查所有机位，点机位状态查看双流详情。「全部录制」会对支持新版接口的设备自动预检，个别设备在预检后仍可能掉线或无法启动。旧版设备缺失新字段时沿用原有就绪检查。

### GET /v1/preflight

在前台只读检查当前输出，不试录、不抢占 RTSP 客户端。返回 `cameraID, output, ready, errors, warnings, battery, charging, heat, clockState`，有读数时提供 `estimateMS, freeBytes, remainingSeconds, writeMbps, audioPeakDb`。用 `ready` 判断能否开始新任务。已在拍摄时 `busy` 属正常状态。要确认已经出图，按下节检查发送帧计数是否递增，再由接收端确认解码成功。控制台 JPEG 不能证明 RTSP 有人在收流。

| 字段 | 机器码 |
| --- | --- |
| errors | camera 相机未就绪、format 格式或方向不支持、microphone 音频权限不足、storage 目录或空间不可用、overheat 严重过热、busy 忙、network 绑定地址不可用 |
| warnings | lowBattery 低电量、hot 高温、storageUnknown 容量或目录状态未知、lowStorage 余量低、clock 校时待检查、mainBusy 或 previewBusy 有客户端正在播放 |

`remainingSeconds` 用可用空间和当前写入速率估算，未开录时采用目标码率。录制状态也可返回 `writeMbps` 和 `audioPeakDb`，分别表示近期封装器接受的媒体数据速率和音频峰值 dBFS。iOS 速率只计压缩视频，Android 包含已写入的音频。此速率不代表磁盘持续写入上限。缺少音频样本时省略峰值。

### 主流和预览流

`GET /v1/stream` 新增 `rtspPort, mainPath, previewPath, codec, audioEnabled, previewEnabled, main, preview`。路径带前导斜杠，地址为 `rtsp://<手机可达IPv4>:<rtspPort><mainPath 或 previewPath>`，指定绑定地址时使用对应接口。客户端优先用 `main` 和 `preview` 两个独立对象判断状态，兼容旧设备时检查字段是否存在。

| 每路字段 | 含义 |
| --- | --- |
| enabled, available | 是否配置开启、该挂载当前能否提供服务。客户端占用另看 playing 和 client |
| playing, paused, encoding | 是否正在播放、客户端是否已暂停、是否有编码活动。服务启动预热期间也可能编码 |
| client, transport | 当前客户端和 TCP 或 UDP，未知时空字符串 |
| fps, mbps, frames | 最近发送帧率、视频发送 Mbps、当前播放已发送帧数。UDP 写入成功不等于接收端收到了帧 |
| droppedFrames, queue | 丢帧计数、待发送视频帧数 |
| reason | 可用时为空。常见值包括 disabled、stopped、starting、recording、unsupported、hdr、bind_failed、thermal、memory、slow、encoder、stalled。未知值按暂不可用处理 |

RTSP 主路和预览路各允许一个播放客户端。TCP、UDP 支持 `PAUSE` 和重新 `PLAY`，暂停停止该路发送，另一条流或 MP4 继续工作。暂停的会话可被新客户端接管，恢复失败需重新 SETUP。播放器只在本地冻结显示而未发送 PAUSE 或 TEARDOWN 时，服务端仍按正常播放处理。手机端只知道本机发送情况。

### 录像时监看

空闲时在手机「视频与网络 → 网络设置」中开启 RTSP 预览流，或单独发送下列请求。默认关闭。选择 MP4 后直接开录，不必另开主流。录制时 `streaming=false`，`main.enabled=false`，按 `preview.available` 和 `previewPath` 建立独立 RTSP 连接。预览无声，目标约 15 fps、1 Mbps。Android 需 Android 10 起、SDR 及可用的副编码器，iOS 需 17.4 起。高负载、热保护、端口冲突或无法组合相机输出时允许仅保留录像。不要因为预览失败自动停掉录像。控制台的 HTTP 取景仍独立使用。

```sh
curl --http1.1 -fsS -X PUT -H 'Content-Type: application/json' --data '{"previewEnabled":true}' "$base/stream"
curl --http1.1 -fsS "$base/preflight"
curl --http1.1 -fsS "$base/stream" | jq '{rtspPort,mainPath,previewPath,main,preview}'
```

### 拍摄预设和辅助工具

相机底部点「配置」，可按当前分辨率和帧率选择长效、均衡或高速运动，也可点「保存与套用预设」复用固定参数。相机与控制台可保存、复制或粘贴同一份 JSON 预设，支持足球、室内、直播、长时间四个内置方案。示例使用 1080p60。远程选择推荐配置见[切换配置模式](#切换配置模式)。固定参数预设仍使用下方的 v1 JSON，不含 `mode`。

```json
{"version":1,"name":"训练","resolution":"1920x1080","fps":60,"bitrate":25,"recordingBitrate":60,"gop":5,"adaptiveBitrate":true,"shutter":500,"stabilization":false}
```

可选的 `orientation`、`codec` 用于检查是否匹配。客户端先核实各机位空闲和格式能力，通过 `PUT /v1/stream` 写入六项视频设置，再利用 `PUT /v1/director` 分别设置快门和防抖，按步骤回读。使用 `stabilizationSupported` 判断是否支持防抖。部分成功时请确认各机位实际参数。

「拍摄工具」中的水平仪和构图参考线只显示在手机取景画面，隐藏控件时一起隐藏。防误触及极暗模式长按解锁，拍摄时保持应用在前台。

## 一次查询所有镜头能力

从 **v1.8.0** 起，Android 和 iOS 的 `GET /v1/capabilities` 返回手机和全部可识别镜头的能力，包括暂时不能切换的镜头。打开应用并授予相机权限后即可查询，不需要先推流。v1.7.1 及更早的正式版没有该路径，返回 404 时可退回 `GET /v1/camera` 和 `GET /v1/stream`。

```sh
curl --http1.1 -fsS "$base/capabilities"
```

应用在后台读取相机和编码器元数据。查询复用这些结果，不会打开其他摄像头、切换镜头、创建试探编码会话或更改设置。应用刚启动时，能力表尚未准备好会返回 409，可等待 500 毫秒后重试。返回 200 时即使 `ready=false` 也可展示能力，等 `ready=true` 再操作镜头。

**推流时建议缓存能力表。** 首次请求保存响应头中的 `ETag` 和 JSON，按设备分别缓存。后续查询在 `If-None-Match` 头中原样带回该值（保留双引号）。若快照未变，返回 `304 Not Modified`，没有正文，继续用本地副本。若快照已更新，返回 200，替换正文与标签。没有本地副本时省略该请求头。

例如上次收到 `ETag: "abc123"`，下次请求可发送以下报文。实际使用时替换地址与标签。

```http
GET /v1/capabilities HTTP/1.1
Host: 192.168.1.50:9124
If-None-Match: "abc123"
```

推流时，同一份能力表的完整下载额度由所有客户端共享，允许连续 3 次，之后每 100 毫秒恢复 1 次，最多累积 3 次。缓存命中返回 304，不占用额度。超出额度返回 `429 Too Many Requests` 和 `Retry-After: 1`，请至少等待 1 秒后再查。新快照有独立额度。此限制仅用于推流中的能力表下载，不限制其他控制接口。

建议在连接、切换镜头、启停推流或改变格式后查询。需要轮询时可从每秒一次开始，同一设备避免并发堆积。每次请求都会建立 TCP 连接，密集轮询仍会与 RTSP 竞争无线带宽。

以下示例只展示一个镜头和一种分辨率。数值仅用于说明字段。

```json
{
  "cameraID": "CAM-123456",
  "platform": "android",
  "deviceName": "Example Phone",
  "model": "example",
  "osVersion": "16",
  "appVersion": "1.9.0",
  "ready": true,
  "streaming": true,
  "lens": "0",
  "resolution": "3840x2160",
  "fps": 30,
  "codec": "h265",
  "hdr": false,
  "maxBitrate": 60,
  "bitrateOptions": [1,2,3,4,5,6,8,10,12,15,20,25,30,35,40,45,50,55,60],
  "maxRecordingBitrate": 160,
  "recordingBitrateOptions": [1,2,3,4,5,6,8,10,12,15,20,25,30,35,40,45,50,55,60,80,100,120,150,160],
  "lenses": [
    {
      "id": "0/2", "kind": "wide", "position": "back",
      "name": "后置主摄", "nameEn": "Wide", "selectable": true,
      "switchZoom": 1, "minZoom": 0.6, "maxZoom": 10,
      "focalLengthMm": 5.85, "equivalentFocalLengthMm": 24, "opticalZoom": 1,
      "manualFocus": true, "autoFocus": true, "torch": true,
      "whiteBalances": ["AUTO", "DAYLIGHT"],
      "stabilization": true, "ois": true, "eis": true,
      "hdr": true, "lowLightBoost": false, "manualExposure": true,
      "minEV": -3, "maxEV": 3, "evStep": 0.333333,
      "minISO": 50, "maxISO": 6400, "minExposureNs": 100000, "maxExposureNs": 100000000,
      "formats": [
        {
          "resolution": "3840x2160",
          "captureFps": [24, 30, 60],
          "fps": [24, 30, 60],
          "h264Fps": [24, 30],
          "h265Fps": [24, 30, 60],
          "hlg10Fps": [24, 30],
          "availableFps": [24, 30, 60],
          "recordingBitrateLimits": {
            "h264": {"24": 150, "30": 150},
            "h265": {"24": 160, "30": 160, "60": 200},
            "hlg10": {"24": 160, "30": 160}
          }
        }
      ]
    }
  ]
}
```

### PC 端如何选择参数

1. 用 `cameraID` 区分手机，用 `lenses[].id` 区分该手机上的镜头。中文界面显示 `name`，英文显示 `nameEn`。名称和类型可能重复，不适合作为标识。顶层 `lens` 是已选镜头，自动多摄正在使用的物理镜头见 `GET /v1/camera` 的 `physicalLens`。
2. 选镜头时检查 `selectable`，它与 `GET /v1/camera` 一样考虑当前推流状态和格式。不可选时仍能查看该镜头的能力。在停流、切镜头或更改配置后重新查询。
3. 选分辨率后，只使用该条 `formats[]` 下的帧率。当前配置优先显示 `availableFps`。显式写入 RTSP 码率、GOP 或自适应开关会进入手动模式，此时按实际编码格式选择对应的帧率列表。推流中改变分辨率仍需先停流。
4. 切换前，按目标镜头、分辨率、编码和帧率读取 `formats[].recordingBitrateLimits`。例如上例中 HEVC SDR 4K60 的 MP4 上限是 `recordingBitrateLimits.h265["60"]`，即 200 Mbps。HLG 10 位的 `hlg10` 表没有 `"60"`，不能把 SDR 的上限套用到 HDR。键为十进制帧率字符串，值为整数 Mbps。不同设备即使型号相近也应分别查询。
5. 切换完成后，以 `GET /v1/stream` 的 `formats` 和 `GET /v1/camera` 的变焦、对焦范围为准。镜头能力不会随光线实时刷新，实际画面帧率还受曝光、温度、网络和编码资源影响。

| 字段 | 含义 |
| --- | --- |
| `platform`、`deviceName`、`model`、`osVersion`、`appVersion` | 平台为 `android` 或 `ios`。返回系统提供的设备型号或类别、硬件代号和版本，不读取用户自定义的手机名称 |
| 顶层 `maxBitrate`、`bitrateOptions` | 当前配置的 RTSP 上限及菜单档位，单位 Mbps |
| 顶层 `maxRecordingBitrate`、`recordingBitrateOptions` | 当前配置的本地 MP4 上限及菜单档位，单位 Mbps，与 `GET /v1/stream` 一致 |
| `lenses[].formats[].recordingBitrateLimits` | 每个镜头对应格式的 MP4 上限。分别查询 `h264`（AVC SDR）、`h265`（HEVC SDR）、`hlg10`（HEVC HLG）。无可用帧率时该编码对应空对象。RTSP 另限 60 Mbps，取两者较小值 |
| 顶层 `codec`、`hdr`、`resolution`、`fps` | 当前主码流配置。编码标识为 `h264` 或 `h265`。精确启停阶段见 `GET /v1/stream` |
| `kind`、`position` | 类型为 `auto`、`wide`、`ultra`、`tele`、`front` 或 `other`。位置为 `front`、`back` 或 `other` |
| `minZoom`、`maxZoom`、`switchZoom` | 变焦范围和可选的自动多摄切换参考倍率。参考倍率不保证系统一定切到指定物理镜头 |
| `opticalZoom` | 后置物理镜头相对主摄的等效焦距比，主摄为 1。系统切换阈值请使用 `switchZoom` |
| `focalLengthMm`、`equivalentFocalLengthMm` | 实际焦距与 35 mm 等效焦距。Android 根据传感器尺寸计算等效值，iOS 优先使用系统标称值，按水平视场角估算时 `focalLengthEstimated=true` |
| `manualFocus`、`autoFocus`、`whiteBalances`、`torch` | 手动对焦、连续自动对焦、白平衡预设和补光灯能力 |
| `manualExposure`、`minExposureNs`、`maxExposureNs`、`minISO`、`maxISO` | 手动曝光或快门优先支持、曝光时间范围（纳秒）和 ISO 范围。跨格式的范围仅作参考，快门还要满足帧周期限制 |
| `minEV`、`maxEV`、`evStep` | 曝光补偿范围与可选步长，单位 EV。Android 显示的档位索引乘以步长才是 EV |
| `stabilization`、`ois`、`eis`、`lowLightBoost`、镜头级 `hdr` | 防抖、光学防抖、电子防抖、低照度增强、10-bit HLG 能力。支持表示至少某些配置可用，不表示已开启 |
| `captureFps` | 应用支持的普通相机会话下，根据相机元数据得到的候选帧率，不包含专用慢动作或拍照模式 |
| `fps` | 该分辨率下所有推流编码组合的帧率并集 |
| `h264Fps`、`h265Fps`、`hlg10Fps` | 分别是 H.264 SDR、H.265 SDR 和 H.265 10-bit HLG 的候选帧率。空数组表示没有可用组合 |
| `availableFps` | 在当前编码和 HDR 设置下的候选帧率。Android 停流且开启推荐模式时还允许自动选择另一种编码 |

缺少可选字段表示系统未提供可靠数据。Android 会检查 Camera2、CameraX 及 MediaCodec 声明的格式组合。iOS 依据 AVFoundation 的尺寸、像素格式、帧率和 VideoToolbox 编码器列表筛选。两端都不会为查询实际启动每种编码组合。此接口只读，能查询的能力不一定提供远程写入操作。

## 多机控制台

Android 和 iOS 均可作为控制台或被控相机。首次选择后会记住上次使用的模式。相机模式下，从右上角菜单进入「多机控制台」，正在推流、录制或保存时须先完成当前任务。控制台只使用网络和显示，不需要本机相机或麦克风。可通过「相机模式」切回。原画保存在各机位，控制台不接收原画。

1. 控制手机打开个人热点，机位连入。也可全部连接同一个局域网。无需外部时间服务器和互联网。使用 WPA2/WPA3 热点，不要允许不可信设备加入。
2. 每个机位在相机模式下选择输出并保持前台。选 MP4 时先选好录制目录并授予所需的目录权限。选 RTSP 时由收流端连接该机位的 RTSP 地址。主流与 MP4 互斥，MP4 录制可同时提供低码率 RTSP 预览。
3. 在控制端点「＋ 添加机位」，选择发现的机位（Bonjour/DNS-SD `_rtspcam._tcp`）即可连接。若热点限制组播或发现的地址过期，可填写相机在该网络中的 IPv4。机位有多个网络接口时请核对所用地址。机位 IP 改变后需在控制台更新地址。
4. 支持最多 8 台机位，每页并排显示两路。点页码翻页，点画面放大或还原。每台可独立选择关闭、低（长边 320 像素）或高（长边 640 像素）。控制台按缩略图实际宽高比显示，竖屏画面可在两侧留黑。顶部「纯控制」暂停所有机位的 `GET /v1/preview` 请求，保留状态刷新和控制操作。点「恢复取景」按各机位保存的档位恢复，隐藏机位继续只刷新状态。此开关不改变被控端本机预览、录制或推流。
5. 左上角显示在线数和在线机位的最低已知电量，点开可查看每台机位的名称、IP、电量、充电标记和温度信息。电量 ≤ 15% 时提醒，无法读取时显示「—」。点列表里的机位可跳到对应页面。点画面下方的状态栏可查看机位详情。正常录制（REC）和推流（LIVE）显示绿色边框，空闲时为中性边框。已连接后失联、存储不可用、保存未确认或严重过热等异常显示红框。
6. 每路可单独调参，启停按钮跟随机位已选的输出。MP4 使用 `PUT /v1/recording` 的 `recording`，RTSP 使用 `PUT /v1/stream` 的 `streaming`，不会切换输出。底栏的「统一参数」「同步校时」包含当前页以外的机位。「全部录制」需要所有机位在线且 MP4 就绪，先测时再预约。底栏「停止录制」只作用于录制中的机位，RTSP 需按机位单独停止。
7. 逐台确认 REC、计时递增、容量和温度。断线后不会发送停止命令，也不会重放失联时的控制操作。已受理的预约和已经开始的录制由相机自己执行。重连后核对状态、会话号和文件。全部停止后等各机位保存成功再拔盘。Android 和 iOS 控制台收到停止响应后会回读各机位的录制状态，已在录制的机位还须返回文件名、正数文件大小和时长。显示「停止或保存未确认」时，请检查机位本地状态，控制台不会自动重发停止指令。系统中断、锁屏、过热、写盘错误仍可能结束录制。

### 控制台调参

- 拍摄前打开「参数 → 视频 → 拍摄方向」选择横屏、自动或竖屏。也可从「统一参数 → 视频」批量设置。选中的机位均支持此功能时才显示该项。选择自动后，方向由各机位独立判断。详见[拍摄方向](#拍摄方向)。
- 点机位下方的「参数」进入「镜头」「画面」「视频」三页。变焦、手动对焦、ISO、曝光补偿、GOP 和码率都可以点选预设、滑动或用加减键微调。更多档位可左右滑动查看。拖动滑条只在松手后发送一次，不需要输入数字。切回自动对焦请点 AF 或「自动」。
- 「统一参数」只列出所选机位共有的候选值。各机位曝光补偿步长不同时请单独调整。统一调参会分别请求每台机位，个别机位忙碌、切换镜头或掉线时不会回滚其他已成功的操作，操作后应核对实际值。
- 控制台直接显示相机上设置的[相机名称](#比赛名称和相机名称)（`cameraName`）。如需改名，请在相机上修改，控制台刷新后会同步显示。未获取名称时显示 `cameraID`，尚未获取 ID 时显示 IP 地址。

### 局域网直连

相机模式下的 HTTP 服务只接受来自私有 IPv4（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`）和链路本地 IPv4（`169.254.0.0/16`）的连接。相机不区分控制端，同一网络中的其他设备也可以操作。升级后，旧版保存的授权不再限制访问。请在路由器或热点上限制接入设备。

自定义控制端可直接发送上表中的请求。相机不要求身份请求头，也不下发签名挑战。使用 `GET /v1/recording` 的 `controlAccess` 字段识别新协议。旧版相机可能仍要求配对，建议同步更新相机与控制端。

操作前核对 `cameraID`、输出方式和就绪状态。相机权限、麦克风权限、目录权限、格式支持及忙碌状态等检查仍然生效。请求超时后先回读状态，避免重复发送启停命令。

### 控制台状态

`GET /v1/director` 返回 `cameraID`、`battery`（百分比，负数表示未知）、`charging`、`heat`（0 正常、1 温热、2 高温、3 严重）、`actualFps`、`mbps`、`frames`、`gaps`（按相邻视频时间戳与目标帧率估算的缺帧数）、`maxGapMs` 及图像设置。Android 若能取得电池温度，会额外返回数值型 `batteryTempC`（摄氏度），不可用时省略。它是电池读数，不能代表处理器温度。iOS 仅提供系统热状态，不从 `heat` 推算摄氏度。帧数是提交到封装器的样本数，未逐帧回读。配合 `GET /v1/recording` 查询录制、分段、文件和容量，`GET /v1/stream` 读取视频设置。

控制台可用以下可选字段生成快门、ISO 和曝光补偿控件。它们随当前镜头、格式、帧率和曝光模式变化，切换后请重新读取。旧版机位可能不返回这些字段。

| GET 字段 | 含义 |
| --- | --- |
| `shutterDenominator`、`shutterOptions` | 当前快门分母与该机位接受的常用快门档位数组，0 表示自动。保留原 `shutter` 字段，Android 返回整数，iOS 返回显示文字。iOS「画面 → 运动」单独设置的 `≤1/1000` 表示最长曝光时间，分母为 1000，写入相同分母会切换到固定快门。 |
| `exposureTimeNs` | 高速运动下可选，最近一次传感器曝光时间，单位纳秒。1/500 秒约为 2000000。切换模式后先等几帧，再与 `iso` 一起回读。 |
| `minISO`、`maxISO`、`isoAdjustable` | 当前格式的整数 ISO 范围及当前能否手动调节。自动快门时不可调。iOS 需先选固定快门。 |
| `minEV`、`maxEV`、`evAdjustable` | 可写入 `ev` 的数值范围及当前能否调节。iOS 使用 EV，Android 使用整数补偿档位。固定快门并锁定 ISO 后不可调。 |
| `evStep` | Android 每个补偿档位对应的 EV，已知时提供。例如 `evStep` 为 1/6 时，写入 `ev: 3` 表示 +0.5 EV。与 `GET /v1/capabilities` 中已换算为 EV 的镜头范围不同，批量调参时需逐机换算。 |

`PUT /v1/director` 单字段更新，202 表示已受理。硬件或格式不支持返回 422，忙时返回 409。实际效果以回读为准。

| 字段 | 取值 |
| --- | --- |
| `shutter` | 快门分母整数，如 500 表示 1/500 秒，0 恢复自动 |
| `iso` | `isoAdjustable=true` 时可设置的感光度整数，取决于传感器范围 |
| `ev` | 自动曝光补偿，iOS 为 EV，Android 为设备补偿档位 |
| `stabilization` | 布尔值，防抖 |
| `hdr` | 布尔值，空闲时切换，开启需要 HEVC 和 10 位格式 |
| `filter` | 从 `filters` 选择。0 原色、1 黑白、4 怀旧。iOS 的效果用于 SDR 视频与远程取景，额外消耗 GPU，当前会话有效 |

镜头、变焦、对焦、白平衡继续用 `PUT /v1/camera`，视频格式用 `PUT /v1/stream`，录制分段及立即启停用 `PUT /v1/recording`。

### 控制台取景

`GET /v1/preview` 返回 JSON，`jpeg` 为 Base64 JPEG，`stamp` 为帧标识。图像为空表示等待首帧或暂不可用，相同标识不必重复解码。默认长边最多 640 像素，发送 `X-Preview: low` 改为 320。客户端按 JPEG 的实际宽高等比显示。以长边 640 为例，16:9 横屏通常为 640 × 360，竖屏为 360 × 640，4:3 横屏为 640 × 480。取景不带音频，无需连接 RTSP。约 1.2 秒无请求即停止缩略图转换。

取景帧率和网络开销随设备、温度和画面变化。K80 Pro 在 4K60 录制时按需抽取已经写入 MP4 的关键帧，由硬件解码后缩小，关闭本机预览仍可取景。取景更新速度还受 GOP 限制。解码器不可用、系统内存紧张时会暂停取景，录像优先。Android 录制开始时，若设备无法同时输出录像、本机预览和远程取景，会优先保留录像和正在使用的远程取景。没有远程取景时优先保留本机预览。若仍无法绑定，最后只保留录像。停止录制后按原设置恢复预览。长边超过 1920 像素的录像若中途才请求取景，可能需要等待下一个关键帧，且取决于设备的硬件解码能力。

Android 10 及以上机位在 SDR 推流且有可用硬件解码器时，可按需从正在播放的 RTSP 流抽取关键帧生成缩略图。主流没有客户端播放时，也可使用已在播放的 RTSP 预览流。控制台不另占 RTSP 客户端，长 GOP 会降低取景更新频率。旧系统、HDR 或解码资源不足时可能只能查看状态和控制，主流优先。

### 同步开录

控制台通过 `GET /v1/probe` 获取 `tick`（相机单调时钟毫秒）。使用请求前后控制端单调时钟的中点减去 tick，取 9 次中延迟最低的 5 个有效样本的偏移中位数。过滤 RTT 超过 100 ms 的样本，至少需要 3 个有效样本。用同一个控制端 UTC 和单调时钟锚点换算每台相机的 `offsetMs`。这只为本次录制建立映射，不改变系统时钟或 NTP 配置。

向每台相机分别发送 `PUT /v1/director`。下例只说明结构，必须按实测填入时间。

```json
{"sessionID":"M1830000000000","startAt":1830000003500,"offsetMs":1829980000000.0,"uncertaintyMs":2.1,"matchName":"春季杯决赛"}
```

- `sessionID` 为 1–40 个 ASCII 字母、数字、下划线或短横线。同场共用一个新编号。`startAt` 是控制端目标 Unix 毫秒。机位截止时间为 startAt 减 offsetMs，必须在未来 100 至 5000 毫秒内。控制台默认提前 3500 毫秒预约。
- `uncertaintyMs` 是基于往返延迟和偏移离散程度的估计值，不保证实际误差。低精度网络、硬件启动延迟、关键帧等待和传感器相位都可能影响首帧。
- 202 表示接受，机位预热后仅写入达到目标时间的关键帧及后续视频。Android 在目标附近按视频时间戳短暂预请求关键帧，编码器可能延后响应。返回的状态含 `sessionID`、`startAt`、`uncertaintyMs`、`firstAt`（首帧）、`partAt`（当前段首帧）。时间均为控制端毫秒。
- `matchName` 可选。省略时文件名前缀依次记录场次、相机 ID 和本段首帧 Unix 微秒。传入时使用[比赛目录和相机名称](#比赛名称和相机名称)。
- 批量指令不保证所有设备同时成功。网络超时先查各机位状态。预约后可用正常停止接口取消或结束录制。停止命令分别即时执行。

## 本地与外接存储录制

Android 和 iOS 可选 RTSP 主流或 MP4 录制，均可开启独立 RTSP 预览。录制不依赖网络。远程控制需要 PC 能访问手机的 HTTP 端口。v1.8.0 及以前的正式版没有录制接口。

### 在手机上选择目录

1. 打开右上角菜单 → **输出方式**。选择本机，或点 **选择文件夹、U 盘或移动硬盘**，在系统文件选择器中打开目标文件夹并授权。建议在硬盘上新建一个专用文件夹。目录需支持直接写入和随机访问。云盘、只读目录和部分 USB 文件提供器可能无法录制。
2. 本机默认位置为 iOS「文件 → 我的 iPhone → RTSPCamera」和 Android 10 及以上的 `Movies/RTSPCamera`。Android 7–9 默认使用应用专属 Movies 目录，卸载前请先导出。Android 8 起支持系统目录选择器。
3. 点击红色按钮，确认当前目录或另选目录后开录。按停止后等到提示已保存，再拔盘。录制中不能更换目标，切换目录前请先停止。应用保存目录授权，访问失败不会自动切回手机。请保持应用在前台，切到后台会尝试结束录制。
4. 录制与推流共用分辨率、帧率、GOP、编码和 HDR，分别保存视频码率。选好输出方式后点顶部码率，或从多机控制台的 MP4 Mbps 菜单选择。麦克风打开时写入 AAC 音轨。开录前设置格式，热保护仍然生效。默认按 2 GB 分段，其他策略见下文。异常拔盘、设备锁屏或磁盘已满仍可能损坏当前段。

40、100、200 Mbps 视频分别约需 5、12.5、25 MB/s，即每小时 18、45、90 GB，另需预留音频、封装和瞬时码率峰值的余量。高码率录制前请用目标转接设备和硬盘试录并回放。

空闲时先读 [GET /v1/stream](#查询推流状态)，确认 `maxRecordingBitrate` ≥ 100，再向 `PUT /v1/stream` 发送下面的请求。回读 `recordingBitrate` 为 100 后，按下文单独启动录制。

```json
{"recordingBitrate":100}
```

旧版本若没有这两个字段，只能沿用共享码率。控制端应隐藏独立录制设置，避免把高码率写到 `bitrate`。

### 比赛名称和相机名称

1. 在每台手机的相机模式打开右上角菜单 → **通用设置 → 相机名称**，分别保存「左侧球门」「右侧球门」等名称。清空后恢复默认 `cameraID`。改名不改变设备 ID、RTSP 地址和已录文件。
2. 在多机控制台底栏点 **比赛名称**，输入「春季杯决赛」。本次控制台会话中的单机开录、全部录制都会下发该名称，清空后恢复默认命名。设置只影响之后启动的录制。
3. 每台相机在自己已选择的录制目录下创建或复用比赛子目录。两台机位各自得到 `春季杯决赛/左侧球门.mp4` 和 `春季杯决赛/右侧球门.mp4`。分段或再次开录遇到重名会追加序号，具体以保存后的文件名为准。目录无法创建时请检查录制状态中的 `error`。

`GET /v1/recording` 和 `GET /v1/director` 返回当前 `cameraName` 和本次或最近一次录制的 `matchName`（无比赛名时为空字符串）。旧机位缺少 `matchName` 时应省略该参数。两种名称去除首尾空白后以 NFC 保存，长度为 1 至 40 个 Unicode 码点。禁止路径分隔符、控制字符、`:"*?<>|`、首尾点和 Windows 设备保留名。控制端只传单个名称，不能指定路径。

### 设置录制分段

在手机右上角菜单 → **输出方式 → 录制分段** 选择，或在空闲时单独调用 `PUT /v1/recording`，例如设置为每 30 分钟一个文件。

```sh
curl --http1.1 -fsS -X PUT "$base/recording" -H 'Content-Type: application/json' -d '{"segment":"30min"}'
```

| 分段方式 | `segment` 可选字符串（区分大小写） | 行为 |
| --- | --- | --- |
| 不分段 | `off` | 直到停止都写入同一个 MP4，需确认文件系统支持目标文件大小 |
| 按时间 | `10s`、`10min`、`30min`、`60min` | 以每段第一帧视频的采集时间为起点 |
| 按大小 | `100MB`、`2GB`（默认）、`4GB` | 按本段编码视频字节数，1 GB 为 10 亿字节 |

设置成功返回 200 并在本机保存，下次启动继续使用。设置本身不会开录、切换输出或更改目录。开录、推流及保存期间修改返回 409。未知值、重复字段、与 `recording` 混用返回 400。旧版本 GET 没有 `segment` 字段时请勿发送此设置。

达到阈值后，下一关键帧作为新文件首帧，编码器继续工作。默认命名按 `_1.mp4`、`_2.mp4` 等数字顺序排列。指定比赛名称时首段直接使用相机名，后续分段按 `part` 排序。时间和大小均为目标值，受 GOP、码率波动、音频和封装开销影响，可能略有超出。若存储设备限制单文件大小，需预留余量。最后一段可能较短。逐帧拼接宜按视频时间戳处理，播放器逐个打开文件仍可能有加载停顿。

### 显示存储容量

选择 MP4 输出后，手机显示目标卷的可用空间和总容量，约每 5 秒后台刷新一次，无法读取时显示“容量未知”。存储设备或目录提供方不一定支持查询。可用空间由操作系统报告，有些外接盘按较大的阶梯更新，不能用容量差推算文件大小。

在 RTSP 和 MP4 两种模式下，局域网客户端都可通过 `GET /v1/recording` 查询当前录制目标的容量。仅当相机处于前台且能读到该目标的容量时，响应才包含 `freeBytes`（可用空间）和 `totalBytes`（总容量）两个整数字段，单位为字节。缺失表示容量未知，不能当作零。切换录制目录后请重新查询。

### 查询录制状态

`GET /v1/recording` 可在录制前后及录制期间调用。PC 不能传入文件路径，录制只写入手机上已选择的目标。首次使用未指定目录时默认写入手机。要求写到外接盘时，请先在手机选好硬盘并检查 `destination` 和 `folder`。`folder` 表示用户选定的目录，可能也在本机，不能凭这个字段判断硬件类型。

```sh
curl --http1.1 -fsS "$base/recording"
```

一次成功录制结束后的示例

```json
{
  "cameraID": "CAM-123456",
  "cameraName": "左侧球门",
  "matchName": "春季杯决赛",
  "controlAccess": "lan",
  "consolePaired": true,
  "ready": true,
  "recording": false,
  "starting": false,
  "stopping": false,
  "destination": "folder",
  "folder": "Matches",
  "freeBytes": 84000000000,
  "totalBytes": 128000000000,
  "segment": "2GB",
  "part": 1,
  "file": "左侧球门.mp4",
  "seconds": 40,
  "savedBytes": 201310834,
  "durationMs": 40001,
  "error": ""
}
```

- `controlAccess` 为 `"lan"` 表示通过局域网直接控制。旧版机位可能省略此字段。
- `consolePaired` 是兼容旧客户端的布尔字段，相机在前台且控制可用时为 true。这个值不标识调用方，也不能用来判断录制是否就绪或容量是否可读。
- `ready` 表示可以尝试开始一段新录制。实际创建文件时才知道目录是否可写。录制中或正在保存时为 false。
- 两端的可选字段 `folderAvailable` 表示最近一次后台只读检查的结果。目录失联、只读或确认无空间时为 false，`ready` 也为 false。重新连接后约每 5 秒复查。缺少此字段或容量读数时不能推断目录不可用。重新可用后可尝试开录，`error` 保留上次录制的结果，直到下一次启动。
- `destination` 为 `phone` 或 `folder`。`folder` 是目录显示名或系统标识。`file` 为当前或最近一段的文件名。
- `segment` 为当前分段配置，`part` 为本次或最近一次启动写入的文件序号。尚未开录时为 0，首段为 1。
- `seconds` 是录制计时，按秒更新。`savedBytes` 和 `durationMs` 在停止并回读 MP4 后更新，合计本次已成功封装的分段。状态保存在内存中，重新启动后清零。
- `error` 为空表示尚未报告文件错误。`disk_error` 表示打开、写入或校验失败，检查可写权限、连接和空间。`disk_slow` 表示写入积压达到上限。`disk_empty` 表示没有生成视频帧。

### 开始和停止录制

启停请求体使用布尔字段 `recording`。开始时可以附加 `matchName`，省略时保留默认目录和文件名。录制中请求改为其他比赛名返回 409。开始和停止都异步处理，202 表示已受理，200 表示操作无需重复执行。

单机开录时由手机生成 `takeID`，同步开录使用本次 `sessionID` 作为 `takeID`。停止时可发送 `{"recording":false,"takeID":"M123"}`，将 M123 替换为本次编号。编号不匹配返回 409，避免误停下一场。保存完成后可从手机或外接硬盘直接复制原片。

```sh
curl --http1.1 -fsS -X PUT "$base/recording" -H 'Content-Type: application/json' -d '{"recording":true,"matchName":"春季杯决赛"}'
```

轮询 GET，确认 `recording=true` 再开始计时。如需停止，发送下面的请求。

```sh
curl --http1.1 -fsS -X PUT "$base/recording" -H 'Content-Type: application/json' -d '{"recording":false}'
```

等 `starting`、`recording`、`stopping` 全为 false，核对 `error` 为空、文件名非空、`savedBytes` 和 `durationMs` 大于零。超时先查询状态。录制中写入推流设置或推流中请求开录会返回 409。请先停止正在使用的输出并等到就绪。远程开录会选择文件模式，远程开流会选择 RTSP 模式。已授权目录仍保留。修改格式可在空闲时使用 `PUT /v1/stream`。

## 推流启停和参数

`GET /v1/stream` 和 `PUT /v1/stream` 从 v1.7.0 起可用。v1.6.0 正式版只含相机和校时接口，访问新路径会返回 404。可用 GET 探测是否支持。

### 查询推流状态

```sh
curl --http1.1 -fsS "$base/stream"
```

支持录制的版本还返回 `output`（`rtsp` 或 `file`）和 `recording`。录制期间 `streaming` 为 false。返回示例仅列出两种格式。码率以 Mbps 计，GOP 以帧计。

```json
{
  "cameraID": "CAM-123456",
  "ready": true,
  "streaming": false,
  "starting": false,
  "stopping": false,
  "resolution": "1920x1080",
  "orientation": "auto",
  "effectiveOrientation": "portrait",
  "outputWidth": 1080,
  "outputHeight": 1920,
  "fps": 60,
  "bitrate": 25,
  "maxBitrate": 60,
  "bitrateOptions": [1,2,3,4,5,6,8,10,12,15,20,25,30,35,40,45,50,55,60],
  "recordingBitrate": 100,
  "maxRecordingBitrate": 120,
  "recordingBitrateOptions": [1,2,3,4,5,6,8,10,12,15,20,25,30,35,40,45,50,55,60,80,100,120],
  "output": "file",
  "recording": false,
  "gop": 5,
  "adaptiveBitrate": true,
  "mode": "manual",
  "modeWritable": true,
  "formats": [
    {"resolution": "3840x2160", "fps": [60, 30, 24]},
    {"resolution": "1920x1080", "fps": [120, 60, 30, 24]}
  ]
}
```

- `ready` 表示当前可接收推流设置。`streaming` 表示 RTSP 服务已监听。启动或停止期间观察 `starting` 和 `stopping`。是否有客户端正在收流、每秒实际交付多少帧，需由收流端确认。
- `orientation` 和 `effectiveOrientation` 与 [GET /v1/camera](#拍摄方向) 一致。只通过 `PUT /v1/camera` 写入 `orientation`。
- `outputWidth` 和 `outputHeight` 是按当前方向输出的主流或录像宽、高，单位为像素。自动模式待机时，手机转向可能改变这两个值。启动后请重新查询。
- `resolution` 和 `formats[].resolution` 始终采用横屏规格，竖屏 1080 × 1920 仍使用 `"1920x1080"`。切镜头、切换 HDR 或编码后重新查询 `formats`。只选同一项下的分辨率和帧率，不要把某个分辨率的最高帧率用于所有分辨率。
- `mode` 为 `manual`、`endurance`、`balanced` 或 `sports`。`modeWritable: true` 表示该版本支持[切换配置模式](#切换配置模式)，即使忙碌也保持为 true。缺失或为 false 时只显示当前模式，不发送模式写入。只改分辨率或帧率时保留当前模式，推荐模式可能重新计算其他参数。显式设置 RTSP 码率、GOP 或自适应开关会切到手动模式，与手机界面操作一致。

- `bitrate` 始终是 RTSP 视频目标。`recordingBitrate` 为当前格式下有效的 MP4 视频目标。升级时从原码率初始化一次，此后两者分别记忆。仅修改 `recordingBitrate` 保持 `mode`、`output` 和 RTSP 参数不变，也不会开录。分辨率或编码变化导致上限降低时，回读值暂时限制到上限。换回原配置后仍可使用原目标。
- `maxRecordingBitrate` 是当前手机和配置的可选上限，只读，单位为整数 Mbps。应用上限为 720p 等小尺寸 60、1080p 最高 30 fps 时 100 或更高帧率时 120、1440p 150、4K H.264 150、4K HEVC 200。通常还会按编码器报告的上限下调。iOS 若没有报告具体的最大平均码率，按格式限制，硬件查询失败时最多 60。Android 在未找到匹配的硬件编码器范围时最多 60。切换格式后请重新查询。
- REDMI K80 Pro（24122RKC7C，miro）的普通后置相机和主摄已实测支持横屏 4K60 SDR。此机型的 Camera2 时长表只标到 30 fps，应用结合可选的 60 fps 曝光范围校正。对应的高通 HEVC 编码器在该配置下可接受 200 Mbps 目标，系统声明值为 160 Mbps。这项校正不扩展到 HDR、其他机型或其他编码器。该机录制 4K60 时使用独立的取景视图，预览尺寸由相机协商，实测横屏 MP4 为 3840×2160。重视帧连续性时，建议在手机上关闭预览。
- `bitrateOptions` 和 `recordingBitrateOptions` 是当前配置下从小到大排列的预设档位，包含实际可设置的上限。例如上限为 92 时，80 之后显示 92，不显示 100。接口也接受 1 至上限之间的其他整数，控制端可补上自定义的当前值。录制保留热保护，不受网络自适应降速影响。设置上限不保证存储持续写入速度或实测码率。
- 多机统一设置应取所选设备档位交集，另可加入各机上限中的最小值。旧版本缺失档位数组时，按上限过滤本地预设。缺失 `maxBitrate` 时沿用 RTSP 60 Mbps。缺失 `maxRecordingBitrate` 时隐藏独立录制设置。若缺少按格式的上限表，先切格式，等待就绪后重新读取当前上限。

### 切换配置模式

Android 和 iOS 均通过 `PUT /v1/stream` 单独写入模式。先读 `GET /v1/stream`，确认 `modeWritable` 和 `ready` 为 true，`streaming`、`starting`、`recording`、`stopping` 均为 false，并确认 `GET /v1/camera` 已就绪。以下示例选择高速运动。

```sh
curl --http1.1 -fsS -X PUT "$base/stream" -H 'Content-Type: application/json' -d '{"mode":"sports"}'
curl --http1.1 -fsS "$base/stream"
```

- `endurance`（长效）、`balanced`（均衡）、`sports`（高速运动）按本机分辨率、帧率、HDR 和设备能力选择推荐参数。编码、RTSP 码率、GOP、网络自适应、快门、防抖及 Android 发送队列可能变化。各机位应分别回读，不要用同名固定预设的数值覆盖。
- `sports` 在各帧率下均使用固定 1/500 秒快门（2 ms）和自动 ISO。Android 优先使用硬件快门优先，其次在支持手动曝光的设备上按亮度调整 ISO。镜头无法设置该快门时，Android 回退到运动场景或普通自动曝光，此时 `shutterDenominator` 为 0。iOS 通过设备测光调节 ISO。用 `GET /v1/director` 核对 `shutterDenominator` 和 `iso`，自动调节时不写入 ISO。暗光下达到 ISO 上限后不会延长曝光。
- `manual`（手动）保留当前视频参数，将当前模式的快门和防抖保存为该镜头的手动设置。从高速运动切回手动时，软件测光会保存切换时的 ISO。切换模式会在本机保存，不启停推流或录制，不切换输出，也不改写保存的 MP4 目标码率。
- 空闲时重复选择当前模式返回 200，切换返回 202。轮询 `GET /v1/stream` 确认 `ready`、`mode` 和实际视频设置，快门、防抖用 `GET /v1/director` 确认。超时先回读，避免重复写入。
- 未知模式、大小写错误、重复键、与其他字段混发或写入只读的 `modeWritable` 返回 400。机位未就绪、切换镜头、推流（包括无人观看）、录制及启停期间返回 409。设备不支持目标模式时返回 422，例如 iOS 当前格式不支持 1/500 秒的自定义曝光。

### 写入推流设置

启停命令和参数分开发送。一次可修改多个设置，未通过校验时整批拒绝。返回 200 表示目标状态已满足，202 表示已受理。请等待状态回读匹配再继续操作。设备能力检查通过后仍可能因系统中断、端口占用、过热或编码器故障而启动失败。

| 字段 | 值 | 推流中可写 |
| --- | --- | --- |
| `mode` | 单独发送 `"endurance"`、`"balanced"`、`"sports"` 或 `"manual"`，仅在 `modeWritable == true` 时使用 | 否，须空闲 |
| `streaming` | 单独发送布尔值，`true` 开始、`false` 停止 | 是，停止会断开主码流和预览流客户端 |
| `resolution` | `formats[].resolution` 字符串，如 `"1920x1080"` | 更改时先停止，在线改分辨率返回 409 |
| `fps` | 目标分辨率对应的整数帧率 | 是，重配期间可能短暂停帧 |
| `bitrate` | RTSP 视频目标，1 至 `maxBitrate` 的整数，最高 60 Mbps | 是，实际码率受自适应控制和热保护影响 |
| `recordingBitrate` | MP4 视频目标，1 至目标格式的 `maxRecordingBitrate`，最高 200 Mbps | 否，仅空闲时可写，可与分辨率、帧率等设置一起校验。超限返回 422，推流、录制或保存中返回 409 |
| `gop` | 1–120 的整数，单位帧 | 是，Android 增大关键帧间隔可能重启编码器 |
| `adaptiveBitrate` | 布尔值，是否自动适应网络状况 | 是，关闭后仍保留热保护 |

启动前保持 App 在前台并在手机上授予相机权限。开启音频时还须已授权麦克风。HTTP 无法唤醒已退出的 App。停止推流后只要 App 仍在前台，HTTP 接口就可以继续使用。

下例使用 curl 和 jq。从已停止的状态配置 1080p60 并启动。启动后另行连接手机显示的 RTSP 地址。若设备不支持该组合，请替换为查询所得的值。

```sh
put_stream() {
  curl --http1.1 -fsS -X PUT -H 'Content-Type: application/json' --data "$1" "$base/stream"
}
wait_stream() {
  for attempt in $(seq 1 40); do
    curl --http1.1 -fsS --max-time 2 "$base/stream" |
      jq -e --argjson running "$1" '.ready and (.starting == false) and (.stopping == false) and (.streaming == $running)' >/dev/null && return 0
    sleep 0.25
  done
  return 1
}
wait_stream false &&
  put_stream '{"resolution":"1920x1080","fps":60,"bitrate":25,"gop":5,"adaptiveBitrate":true}' &&
  wait_stream false &&
  put_stream '{"streaming":true}' &&
  wait_stream true
```

推流中改为 30 FPS、15 Mbps、GOP 15，然后回读。

```sh
put_stream '{"fps":30,"bitrate":15,"gop":15}' &&
  wait_stream true &&
  curl --http1.1 -fsS "$base/stream"
```

结束推流。换分辨率时，等这一步完成后再发送新配置、重新启动并重连 RTSP。

```sh
put_stream '{"streaming":false}' && wait_stream false
```

### 设置保存与恢复

分辨率、帧率、两套码率、GOP 和自适应开关保存在本机。最后选择的镜头会在下次打开 App 时恢复。变焦、手动或自动对焦、白平衡按镜头分别保存，自动多摄也有独立的一组。切换镜头后等待就绪，再按需覆盖该镜头的参数。设备不再支持原配置时以实际回读为准。启停命令只影响当前会话，下次打开 App 不会自动开流。

## 远程调整相机

先查询 `GET /v1/camera`。机位标题显示 `cameraName`，缺失时显示 `cameraID`。镜头菜单按当前语言显示 `lenses[].name`（中文）或 `nameEn`（英文）。旧版本未提供镜头名称时用 `kind` 映射，重名时用焦距或序号区分。切换镜头始终发送该机位的 `id`。只在 `ready=true` 且 `switching=false` 时写入。`streaming=true` 只表示推流服务已开启，无法据此判断是否已有客户端收流。启停和编码参数使用独立的 `/v1/stream`。

| 单次请求体示例 | 使用条件 |
| --- | --- |
| `{"lens":"0/2"}` | 用该设备 `lenses[]` 中 `selectable=true` 的字符串 `id` 替换示例值 |
| `{"zoom":2}` | 绝对倍率，介于 `minZoom` 和 `maxZoom` 之间，包含两端 |
| `{"focus":"auto"}` | 需要 `autoFocusSupported=true` |
| `{"focus":0.75}` | 需要 `manualFocusSupported=true`，0 最近、1 最远，不代表固定物距 |
| `{"whiteBalance":"DAYLIGHT"}` | 从 `whiteBalances` 选取，区分大小写 |
| `{"orientation":"portrait"}` | 空闲时设置[拍摄方向](#拍摄方向)，支持 `"landscape"`、`"auto"` 或 `"portrait"` |
| `{"rotated180":true}` | 仅 iOS 支持倒装旋转，传 `false` 恢复 |

例如，确认当前镜头支持 2 倍变焦后执行以下命令。

```sh
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data '{"zoom":2}' "$base/camera"
curl --http1.1 -fsS "$base/camera"
```

每台手机串行发送指令。收到 202 后，每隔 250–500 ms 回读一次，直到相机就绪、切换结束且对应字段匹配。若 5 秒后仍未匹配，停止后续写入并检查设备。手动对焦和变焦值允许浮点舍入误差，回读值不能证明已经合焦。

运动场景建议先选 `kind=auto` 的逻辑多摄，再查询目标镜头的 `switchZoom`，将其作为 `zoom` 发送。通过 `physicalLens` 查看系统实际使用的镜头。强制更换 `lens` 会短暂停帧，部分机型在自动多摄下不支持手动对焦。详见[相机响应示例和自动切镜](ios/SYNC.md#远程相机控制)。

### 拍摄方向

在 Android 相机右上角选择「设置 → 拍摄方向」，在 iOS 选择「更多 → 拍摄方向」。也可用单字段 `PUT /v1/camera` 设置。每台相机独立保存选择，下次启动沿用。

| `orientation` | 界面 | 行为 |
| --- | --- | --- |
| `"landscape"` | 横屏 | 默认。按横屏尺寸输出 |
| `"auto"` | 自动 | 待机时跟随相机手机的稳定朝向，平放或短暂晃动时保持上次方向 |
| `"portrait"` | 竖屏 | 按竖屏尺寸输出，宽高互换 |

开始推流或录制时锁定方向，直到停止。即使主流和预览流都无人观看，推流服务仍保持锁定。使用自动模式时，先摆好手机并确认取景方向再启动。停止后恢复跟随。写入未知值或错误类型返回 400，推流或录制期间请求修改方向返回 409。

```sh
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data '{"orientation":"auto"}' "$base/camera"
curl --http1.1 -fsS "$base/camera" | jq '{orientation,effectiveOrientation}'
curl --http1.1 -fsS "$base/stream" | jq '{resolution,outputWidth,outputHeight}'
```

`GET /v1/camera` 和 `GET /v1/stream` 都会返回保存的 `orientation` 及当前生效的 `effectiveOrientation`（`"landscape"` 或 `"portrait"`）。旧版机位可能省略这些字段，此时隐藏方向控件，继续使用原有格式接口。

主流、RTSP 预览流和 MP4 的像素按拍摄方向输出。播放器按各自解码后的画面尺寸等比显示，不要根据 `resolution` 强制横向拉伸或再次旋转。手机预览和控制台取景也保持画面比例。设备对分辨率、帧率、编码及旋转组合的支持可能不同。Android 使用竖屏或自动模式下的反向横屏时，请切换到 SDR，HLG 仅支持标准横屏。

## 设置时间源

多机录制时，让各手机跟随同一个局域网 NTP 服务器。先配置校时，再建立 RTSP 会话。手机只充当 NTP 客户端。下例中的 `host` 是时间服务器地址，`port` 是其 UDP 端口。

```sh
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data '{"host":"192.168.1.10","port":123}' "$base/ntp"
curl --http1.1 -fsS "$base/status"
```

若发请求的 PC 本身提供 NTP 服务，可发送 `{}`，手机默认使用请求方地址和 UDP 123 端口。新配置会自动触发采样。需要额外采样时，再单独执行以下命令。

```sh
curl --http1.1 -i -X POST "$base/sync"
```

### 校时状态

`GET /v1/status` 的响应示例使用虚构地址和读数。尚无样本或平台不支持的统计字段可能省略。

```json
{
  "cameraID": "CAM-123456",
  "server": "192.168.1.10:123",
  "state": "fair",
  "httpReady": true,
  "samples": 6,
  "rejectedBatches": 1,
  "offsetMS": -2.4,
  "rttMS": 8.2,
  "estimateMS": 5.1,
  "driftPPM": 12.3,
  "ageSeconds": 4.7
}
```

`off` 表示未设置，`manual` 表示单次对时，`waiting` 表示等待首批有效样本。`locked`、`fair`、`poor` 分别表示估算误差小于 3 ms、3 至不足 8 ms、至少 8 ms。`holdover` 表示超过 30 秒未获得有效样本，仍沿用已有时钟估计。

建议在拉流前观察至少 40 秒。首次启用采集时间扩展后，已有 RTSP 客户端需要重连以获取新的 SDP。收流端按采集时间对齐，避免按网络到达时间对齐。`estimateMS` 是校时质量估算，无法保证传感器同时曝光。详见 [RTP 时间戳与 RTCP SR](ios/SYNC.md#收流端约定)。

### 单次对时

没有 NTP 服务时可以发送当前 Unix 毫秒时间。下面的第一条命令会停用并清除保存的 NTP 配置。使用 NTP 的设备请跳过本节。

```sh
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data '{"enabled":false}' "$base/ntp"
now_ms=$(python3 -c 'import time; print(time.time_ns() // 1000000)')
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data "{\"unixMS\":$now_ms}" "$base/time"
```

单次对时受网络和命令执行延迟影响，不会持续修正频偏。App 重启或手机休眠后应重新设置。

## 常见错误

| 状态码 | 处理方式 |
| --- | --- |
| 400 | 检查 JSON、字段类型和正文长度。相机写入只能有一个字段。推流启停、配置模式、预览流开关须各自单独发送 |
| 404 | 检查方法、路径、大小写、HTTP 版本和 App 版本 |
| 409 | 检查前台状态、相机和麦克风权限。相机忙时重新查询就绪状态，改分辨率前先停流。单次对时前先停用 NTP，立即采样前则要先配置 NTP |
| 422 | 镜头、参数或分辨率与帧率组合不受支持，重新读取当前镜头的能力和范围 |
| 429 | 能力表完整下载过于频繁，按 `Retry-After` 等待。若为立即校时，至少间隔 3 秒再重试 |

发生超时时先回读状态再决定是否重试。切到后台或来电可能中断采集和 RTSP 连接，恢复前台后检查 `ready` 并按需重新拉流。

[完整协议和弱网恢复](ios/SYNC.md) · [控制接口真机验证](ios/Tests/CAMERA-API.md) · [本地录制码率实测](ios/Tests/RECORDING-BITRATE.md) · [三机同步长测](ios/Tests/THREE-CAMERA.md)

# RTSP Camera HTTP API

适用于 Android 和 iOS v1.6.0。PC 通过 `http://<手机局域网 IPv4>:9124` 控制每台手机。HTTP 端口与 RTSP 端口独立，视频地址以手机显示的 RTSP 地址为准。

**仅在可信局域网使用。** 接口使用明文 HTTP，无身份认证。同一局域网的其他设备也可更改镜头和校时设置。不要将 9124 端口映射到公网。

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
| [GET /v1/camera](ios/SYNC.md#get-v1camera) | 查询镜头、控制范围、就绪状态和当前设置 | 200 |
| [PUT /v1/camera](ios/SYNC.md#put-v1camera) | 每次写入一项相机设置 | 202 |
| [GET /v1/status](#校时状态) | 获取设备标识、时间源和校时质量 | 200 |
| [PUT /v1/ntp](#设置时间源) | 设置或停用 NTP，配置会保存 | 202 新时间源，200 配置未变或已停用 |
| [POST /v1/sync](#设置时间源) | 立即触发一次 NTP 采样，不带请求体 | 202 |
| [PUT /v1/time](#单次对时) | 设置 App 的采集时间基准，不修改系统时间 | 200 |

使用 HTTP/1.1 和表中完整路径。PUT 使用 JSON 对象，必须有一个 `Content-Length`，正文最多 512 字节，不支持分块传输。下方 curl 示例会自动计算正文长度。写入成功时响应体为 `{}`，请检查 HTTP 状态码。

## 远程调整相机

先查询 `GET /v1/camera`。只在 `ready=true` 且 `switching=false` 时写入。`streaming=true` 只表示推流服务已开启，无法据此判断是否已有客户端收流。v1.6.0 的 HTTP 接口不提供启停推流或修改分辨率、帧率、码率和 GOP 的操作。

| 单次请求体示例 | 使用条件 |
| --- | --- |
| `{"lens":"0/2"}` | 用该设备 `lenses[]` 中 `selectable=true` 的字符串 `id` 替换示例值 |
| `{"zoom":2}` | 绝对倍率，介于 `minZoom` 和 `maxZoom` 之间，包含两端 |
| `{"focus":"auto"}` | 需要 `autoFocusSupported=true` |
| `{"focus":0.75}` | 需要 `manualFocusSupported=true`，0 最近、1 最远，不代表固定物距 |
| `{"whiteBalance":"DAYLIGHT"}` | 从 `whiteBalances` 选取，区分大小写 |
| `{"rotated180":true}` | 仅 iOS 支持倒装旋转，传 `false` 恢复 |

例如，确认当前镜头支持 2 倍变焦后执行以下命令。

```sh
curl --http1.1 -i -X PUT -H 'Content-Type: application/json' \
  --data '{"zoom":2}' "$base/camera"
curl --http1.1 -fsS "$base/camera"
```

每台手机串行发送指令。收到 202 后，每隔 250–500 ms 回读一次，直到相机就绪、切换结束且对应字段匹配。若 5 秒后仍未匹配，停止后续写入并检查设备。手动对焦和变焦值允许浮点舍入误差，回读值不能证明已经合焦。

运动场景建议先选 `kind=auto` 的逻辑多摄，再查询目标镜头的 `switchZoom`，将其作为 `zoom` 发送。通过 `physicalLens` 查看系统实际使用的镜头。强制更换 `lens` 会短暂停帧，部分机型在自动多摄下不支持手动对焦。详见[相机响应示例和自动切镜](ios/SYNC.md#远程相机控制)。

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
| 400 | 检查 JSON、字段类型和正文长度。相机写入只能有一个字段 |
| 404 | 检查方法、路径、大小写、HTTP 版本和 App 版本 |
| 409 | 相机忙时重新查询就绪状态。单次对时前先停用 NTP，立即采样前则要先配置 NTP |
| 422 | 镜头或参数不受支持，重新读取当前镜头的能力和范围 |
| 429 | 正在采样或操作过于频繁，稍后查询状态，至少间隔 3 秒再重试 |

发生超时时先回读状态再决定是否重试。切到后台或来电可能中断采集和 RTSP 连接，恢复前台后检查 `ready` 并按需重新拉流。

[完整协议和弱网恢复](ios/SYNC.md) · [控制接口真机验证](ios/Tests/CAMERA-API.md) · [三机同步长测](ios/Tests/THREE-CAMERA.md)

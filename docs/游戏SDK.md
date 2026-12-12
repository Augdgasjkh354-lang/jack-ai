# Kavi Game 1 与《风屿商行》

## 先玩一局

在开发版「工具箱 → 游戏」点「风屿商行」。第一次打开会安装为独立应用，之后同一入口继续最近的进度。在应用库中可以添加桌面快捷方式，或进应用工作室修改自己的版本。删除独立应用也会删除进度，再点游戏入口会安装全新的副本。

带着 120 枚金币、6 箱货舱从橘湾出发。买蜜橘，预留航费，点「航线」查看下一天的卖价和各港需求。当地委托会消耗货物并提高声望，先交货再出售多余的箱子。居民会记住交易与到访情况，完成委托会增加信任和报酬。每五天，其他港口会调整订单。

- 第 18 天结束前，持有 1000 枚金币并获得 3 星声望即可获胜。达标或到期后均可继续自由航行。
- 满 2 星解锁霞浦。货舱升级可多装货，风帆升级可以省航费。缺钱时去航线页打工一天。
- 每次交易、抵达、改装与打工后自动保存。途中退出会从起航前恢复。右上角「存档与设置」有三个手动档位和重新开局。重新开局保留手动档。
- 有标准手柄时，可尝试左右方向切换标签，上下选择按钮，A 确认，B 打开设置或关弹窗。设备和 WebView 必须支持 Gamepad API。键盘左右键可切换标签。
- 内置原版的委托页可以主动点一次模型建议，会发送当前港口、天气、需求、货物数量、现金和这位居民最近的事件，使用已配置的后台模型并计入用量。模型只提供建议，不改交易结果。缺少配置或请求失败时使用本地提示。工作室检查、试用、改版以及 ZIP 导入均不继承内置游戏的模型权限。

## 自制游戏

应用工作室新建多文件应用，入口 HTML 的前 4096 个字符中加入以下两行，保持引号和顺序。manifest.json 里也可以指定 kind 为 game 和 orientation 为 landscape。要求独立应用模式。应用内和工作室检查使用同一份内置脚本，普通网页不会注入游戏引擎。

```html
<meta name="kavi-kind" content="game">
<meta name="kavi-sdk" content="1">
```

最小示例，在页面放一个 canvas 后运行

```js
const G = KaviGame
const { ctx } = G.canvas(document.querySelector('canvas'), 320, 180)
const slots = G.saves()
const ship = slots.read() || {x:0,y:80,vx:40,vy:0}
G.scene('帆船', assets => ({
  step(dt) {
    G.move(ship, dt)
    if (ship.x > 320) ship.x = 0
  },
  draw() {
    ctx.clearRect(0, 0, 320, 180)
    ctx.fillRect(ship.x, ship.y, 20, 8)
  },
  pause() { slots.write(ship) }
}))
```

| 接口 | 使用方式 |
|---|---|
| scene(name, init) | 同时运行一个场景，init 同步返回回调对象。切换时调用旧场景 exit，释放资源引用并终止信号。 |
| step(dt, pad)、draw(t, alpha) | 固定 60 Hz 逻辑步长，dt 为秒，每帧最多追赶 100 毫秒。渲染 t 为动画帧时间戳，单位毫秒。游戏计时优先用 dt。 |
| pause、resume、trim、exit、button(index) | 处理后台、恢复、内存压力、卸载及手柄按下。需要主动停止自建 Worker，释放自建纹理和缓存。 |
| assets.image、assets.json、assets.sound | 按应用内相对路径异步加载，返回 Promise。异步完成时先看 assets.signal.aborted。切场景会取消尚未完成的读取，取消时可能返回 null。监听器可传同一 signal，切场景后自动解绑。 |
| assets.release(path) | 释放本场景用完的指定路径资源，下一次访问会重新加载。收到 trim 可按需释放缓存，不再使用旧的图片对象。 |
| canvas(node,w,h)、move(body,dt)、touches(a,b) | 逻辑分辨率绘制和 point(event) 坐标转换。位置速度使用 x、y、vx、vy，可加 ax、ay。矩形碰撞使用 x、y、w、h。 |
| particles(limit) | 创建限制数量的粒子集合，emit(x,y,vx,vy,秒)、step(dt,重力)、draw(ctx,颜色)、clear()。 |
| play(频率或音频缓冲,秒,音量)、mute(布尔值)、haptic() | 在用户手势后播放音效。最多 12 个并发声音，触觉遵循系统设置。 |
| saves() | 同一页面的不同场景共享档位表。read(id)、write(state,id)、time(id) 默认 auto，手动 1、2、3。写入返回成功与否。四个档位共用 jack.save 整体容量限制，不要与其他整份写入混用。 |
| remember(actor,event)、speak(actor,world,fallback) | 角色保留最近八条短事件，跟随游戏状态一起存档。speak 为异步调用，无模型权限时返回离线回答。请由用户主动触发。 |
| stats()、probe3D() | 查询场景和运行情况。需要测试 WebGL 2 时再创建短期上下文，画三角形并读取像素，随后释放。 |

## 性能与 3D 边界

「存档与设置 → 运行诊断」显示网页动画回调速率、最近采样窗口超过 34 毫秒的次数、当前场景的缓存项数与 Android 宿主 Java 堆用量。它们不能代表整机内存、GPU 使用率或温度。后台暂停时清理可重建的场景缓存，切场景时清理旧引用。

WebGL 2 探针只能确认基础绘制能力。《风屿商行》使用 Canvas 2D。尚未集成原生 3D 引擎。下一步真机验证建议在常用机、低内存机上各连续运行 15 分钟，记录开局和结束的堆用量及慢帧，切后台、熄屏再恢复，比较不同 WebView 版本的图形测试结果。若需原生引擎，先以同一场景比较启动、包体、帧时间和温升。

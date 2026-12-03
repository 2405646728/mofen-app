# 磨粉算价

家里磨粉用的 Android 计价 App，黑白单色、全屏手机布局。

- 葛根 **30 元 / 100 斤**
- 木薯、焦树、其他 **20 元 / 100 斤**
- 现金金额四舍五入到 **0.5 元**（16.4 / 16.6 都按 16.5 收）
- 内置数字键盘，不调用系统输入法
- 左右滑产品图切换品种
- 保存时只填顾客名字；桶号、现金 / 微信 / 未收保存后在记录详情里补
- 记录按天汇总，支持搜索、未收筛选
- 删除记录使用应用内确认框（WebView 里不依赖 `window.confirm`）
- 首次打开有 3 步使用引导
- 计价 / 记录切换带滑动动效，不是硬切
- 更新弹窗显示版本号和本次更新内容；不强制更新，可下次更新；启动提示可勾选「这次更新不再提醒」
- 顶部状态栏 / 底部导航栏按真实安全区留白，全面屏不遮挡内容

## 下载

最新 APK 在 [Releases](https://github.com/2405646728/mofen-app/releases/latest)：

`https://github.com/2405646728/mofen-app/releases/latest/download/mofen-app.apk`

包名 `com.molin.mofen`，minSdk 24，targetSdk 34。

## 云端备份

记录默认只在本机。开启后，App 会在每晚联网时静默上传，按日期归档到**私有**仓库：

- [`2405646728/mofen-records`](https://github.com/2405646728/mofen-records)
- `records/YYYY-MM-DD/records.json`
- `records/YYYY-MM-DD/records.csv`

### 一次性开启

1. 在 App 的「记录」页点底部「云端备份」。
2. 点「打开 GitHub 创建令牌」，或在电脑上打开 <https://github.com/settings/personal-access-tokens/new>。
3. 创建 **fine-grained token**：
   - Repository access：**Only select repositories** → `mofen-records`
   - Repository permissions → **Contents: Read and write**（Metadata 会自动带上只读）
   - 设置一个有效期，生成后复制令牌。
4. 回到 App，把令牌粘贴到「GitHub 令牌」，点「保存并验证」。
5. 验证通过会自动做一次首次备份；以后每晚自动上传，也可以点「立即备份一次」。

令牌只保存在手机 App 的私有 SharedPreferences 里，不会写进 APK，也不会进入这个公开仓库。仓库是私有的，顾客姓名和收款信息不会公开。

> 说明：Android 的 JobScheduler 会在每晚尽量执行；如果手机整晚关机或系统省电策略严格限制，会在下次打开 App 时补传。需要完全确定时间时可点「立即备份一次」。

## 在线更新

App 启动后静默检查，记录页底部也有「检查更新」。

- 更新清单：[`update.json`](update.json)
- 安装包地址：GitHub Release 的 `latest/download/mofen-app.apk`
- 更新必须使用同一签名；本项目签名文件 `mofen.keystore` 不提交到仓库
- 发布新版本时：提高 `versionCode` / `versionName`，重新签名打包，把 APK 作为 `mofen-app.apk` 上传到新 Release，再更新 `update.json`

## 构建

需要 Android SDK：`build-tools/36.0.0`、`platforms/android-34`，以及 JDK 8+。

```bash
# 先生成 WebView 用的 app.html（注入全屏与安全区覆盖样式）
python -I tools/build_app_html.py

# 构建、签名、验证（签名密码通过环境变量传入，不写进仓库）
MOLIN_KEYSTORE_PASS='你的签名密码' bash tools/build_apk.sh
```

`tools/build_apk.sh` 里硬编码了本机的 SDK 路径；换机器时请改成本地路径，并用自己的 `mofen.keystore`。签名文件、密码、APK、构建目录都不会入库。

## 目录

- `prototype.html`：网页原型 / 业务界面源码
- `android-build/app/src/`：WebView 壳、在线更新、云端备份
- `android-build/app/assets/app.html`：构建时从原型生成
- `android-build/app/app-overrides.css`、`app-compact.css`：App 全屏与安全区适配
- `tools/build_app_html.py`、`tools/build_apk.sh`：构建脚本

## 隐私

- 公开仓库只放代码、更新清单和 Release，不含顾客记录。
- 每日记录只写入私有仓库 `mofen-records`。
- GitHub 上传令牌只存在手机本机；公开仓库和 APK 中都没有令牌。

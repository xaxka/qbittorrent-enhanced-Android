# 0001 为 Android 搜索运行时内置 CPython

- **状态**: Accepted
- **日期**: 2026-12-14

> **实施与验证说明**：本记录描述已接受的目标架构，解释器打包、配置播种、
> 自检与错误呈现均已按此实现。CPython 3.13.15 + getpath `exec_prefix` 补丁
> 版本的 GitHub CI 已完成：三个 ABI 的 qbt-nox 构建与 Android APK 构建均通过，
> 包括产物内容与签名检查。真机安装插件、执行真实搜索以及 `exec_prefix`
> 日志验证仍未完成，因此本文不声称“已在真机上验证可用”；具体边界见
> “验证”一节。

## 背景（Context）

本项目只驱动随 APK 内置的 `qbittorrent-enhanced-nox` 引擎，搜索功能依赖
qBittorrent 的搜索引擎及其 Python 插件（`nova2.py`）。Android 没有系统
`python3`，应用也不能假设用户安装了 Termux、拥有 root 或愿意手动配置
运行时。固定版本的 qBittorrent-Enhanced 引擎在
`src/base/utils/foreignapps.h` 中把 `MINIMUM_SUPPORTED_VERSION` 设为
`3.13.0`：未配置解释器路径时，它会依次在 `PATH` 中查找 `python3` 和
`python`；两者都不存在时记录 `Failed to find python3 executable` /
`Failed to find Python executable`，Web API 随后返回
“Python must be installed to use the Search Engine.” 一类错误。插件安装、
启用和搜索因此级联失败，部分路径还会显示 “Plugin … is not supported.”，
容易被误判为插件本身不兼容。

Android 的平台约束决定了运行时不能随意放置：

- 自 Android 10 起，应用不能执行写入自身可写数据目录（如 `filesDir`、
  下载目录）的代码（W^X）。可执行的随包代码只能位于安装器管理的只读
  `nativeLibraryDir`。
- 非 debuggable APK 的安装器只从 `lib/<abi>/` 抽取文件名以 `lib` 开头、
  以 `.so` 结尾的条目到 `nativeLibraryDir`；普通文件或 `.zip` 不会自动出现
  在该目录。
- 运行期下载解释器会引入网络依赖、完整性校验和供应链风险，也违背“安装
  即用”的发布方式。

在最初实现中，项目内置的是 CPython 3.12，但真实引擎的版本检查直接拒绝了
它（低于 3.13.0），因此实现被修正为 CPython 3.13，并重新处理 3.13
`getpath` 的前缀解析差异。qBittorrent 启动搜索子进程时使用 `-I`
（隔离模式）和 `-Xutf8=1`；`-I` 会忽略 `PYTHONHOME`/`PYTHONPATH`，所以
解释器必须不依赖环境变量自行定位 `prefix` 与 `exec_prefix`。

## 决策（Decision）

1. **随 APK 内置 CPython 3.13。** 在 CI 中按 `arm64-v8a`、`armeabi-v7a`、
   `x86_64` 三个 ABI 交叉编译 CPython，扩展模块静态链接，不生成
   `lib-dynload`。搜索插件需要的 `_ssl`、`_hashlib`、`_socket`、`select`、
   `zlib`、`_bz2`、`_lzma`、`_json`、`pyexpat`、`_elementtree` 等模块必须
   进入静态模块表；OpenSSL（以及 zlib、bzip2、liblzma）同样静态链接，且
   OpenSSL 必须启用线程支持，供 `_ssl`/`_hashlib` 使用。构建在缺少任一必需
   模块、仍存在共享模块或出现 `lib-dynload/*.so` 时直接失败。
2. **按 Android 安装器规则命名两个负载。** 解释器以 PIE 可执行文件形式
   打包为 `libpython3.13.so`；纯 Python 标准库归档以
   `libpython313.zip.so` 打包。两者都放在 `jniLibs`，由安装器解压到
   `nativeLibraryDir`，应用不从可写目录执行原生代码，也不依赖从可写目录
   `dlopen` 扩展模块。
3. **修补 CPython 3.13 的 `getpath`。** 把标准库 zip 的 `ZIP_LANDMARK`
   改为扁平的 `libpython313.zip.so`；当 `prefix` 由旁边的该 zip 确定时，
   在 `exec_prefix` 搜索之前令 `exec_prefix = prefix`。这样在 `-I`、没有
   `PYTHONHOME`/`PYTHONPATH` 的情况下，`prefix` 与 `exec_prefix` 都解析到
   `nativeLibraryDir`，不会出现 “Could not find platform dependent
   libraries” 警告。补丁在构建期校验冻结后的 `getpath` 确实进入最终二进制。
4. **把 `nova2.py` 的进程池改为线程池。** 构建期将
   `multiprocessing` 的 `spawn` + `Pool` 替换为
   `concurrent.futures.ThreadPoolExecutor`。Android 应用通常没有可写的
   `/dev/shm`，`Pool` 初始化时的 `sem_open` 会以 `Errno 38` 失败；`spawn`
   还要求子进程重新导入 `__main__`。搜索是网络 I/O 密集任务，线程池语义
   等价、启动更快、内存更省，也不依赖 `/dev/shm`。补丁用精确的 old/new
   串和 count 校验，上游文件改版导致失配时构建立即失败。
5. **应用管理 `Search\pythonExecutablePath`，但保留用户自定义路径。**
   首次播种或该键为空时，写入当前 APK 的内置解释器路径；应用在私有
   SharedPreferences 中记录“自己最后写入的值”。只有该精确值会在
   `nativeLibraryDir` 变化（重装/更新）或运行时升级（3.12 → 3.13）时被
   迁移；任何其他非空值都视为用户选择，永不覆盖。若新 APK 不再携带运行时，
   则把应用自己记录的失效路径清空，回退到引擎的自动探测。
6. **自检与错误呈现分离。** 每个应用进程最多运行一次有界自检：超时
   10 秒、输出上限 4 KiB，检查必需模块能否导入、版本是否不低于 3.13、
   是否出现前缀解析失败标志。自检失败只影响搜索诊断，不阻止内置
   torrent 引擎启动；UI 仅在运行时 `MISSING`/`FAILED` 时显示提示条。
   Web API 错误被分类为“Python 运行时缺失/损坏”与“插件不兼容”两类，
   避免把版本或打包问题误报成插件问题。
7. **完整保留上游许可资产。** 随 APK 打包 CPython、bzip2、XZ/liblzma 等
   组件的完整上游许可文本，并在 `NOTICE.md` 中保留归属与许可说明，满足
   AGPL-3.0 项目的第三方归属义务。

该决策只涉及 Python 搜索插件，与引擎以 `-DPLUGINS=OFF` 关闭的 qBittorrent
Lua 插件引擎无关；Python 搜索插件不受该开关影响。

## 理由（Rationale）

- `nativeLibraryDir` 是 Android W^X 约束下无需 root、无需外部应用即可执行
  随包原生代码的位置；把解释器和标准库都作为 `lib*.so` 交给安装器，省去
  运行期下载、解压和标准库路径配置。
- 静态扩展与静态 OpenSSL 让解释器只依赖 bionic 系统库，避免在应用私有
  目录 `dlopen` 不可执行的模块，也让产物在三个 ABI 上保持一致行为。
- 3.13 是固定引擎的硬性最低版本；继续使用 3.12 会在真实引擎处被拒绝。
  修补 `getpath` 而不是依赖环境变量，是因为 qBittorrent 以 `-I` 启动子进程，
  环境变量方案在隔离模式下不成立。
- 线程池直接绕开 Android 缺少 `/dev/shm` 与 `spawn` 重新导入 `__main__`
  的问题，且搜索任务以网络等待为主，线程模型足够。
- 应用只迁移自己写过的解释器路径，既能在每次安装路径变化时自愈，又不会
  破坏高级用户手工指定的 Python。
- 自检把“能 import”与“版本、前缀正确”分开判断，能在不拖垮引擎的前提下
  暴露打包不完整；错误分类让用户看到可行动的提示。

## 备选方案（Alternatives Considered）

- **依赖 Termux 或用户自装 Python**：需要额外应用、手动安装与维护，无法
  保证版本达到 3.13；Android 的可执行文件限制、应用间集成和生命周期都不可
  控，违背“安装即用”，因此不采用。
- **把解释器放到 `filesDir` 或运行期下载**：Android 10+ 不允许从可写应用
  数据执行原生代码，复制出的解释器无法可靠运行；下载还带来网络依赖、
  完整性校验、供应链与离线安装问题，因此不采用。
- **Chaquopy 或其他“进程内嵌 Python”方案**：qBittorrent 需要的是一个可执行
  文件路径，并自行以 `python -I` 启动独立子进程；JNI/进程内嵌模型与该调用
  方式不匹配，版本与补丁控制也更受第三方框架约束，因此不采用。
- **外接 Jackett/Prowlarr 等聚合服务**：需要用户另行部署服务并处理网络
  暴露，使用体验与 qBittorrent 原生搜索插件生态不同；本项目也没有远程
  服务器模式，因此不采用。
- **用 Kotlin 重写各站点爬虫**：要为每个站点持续适配页面与反爬变化，维护
  成本高，且脱离 qBittorrent 插件生态，因此不采用。
- **把标准库放在 `assets/` 或 `filesDir`（解释器仍留在
  `nativeLibraryDir`）**：纯 Python `.py` 文件和 zip 是数据而非原生可执行
  代码，技术上可行，但代价不小。qBittorrent 以 `-I` 启动子进程，`-I` 会
  忽略 `PYTHONHOME`/`PYTHONPATH`，因此要改 qBittorrent 的调用方式，或增加
  启动器并通过配置/参数把标准库路径传进去；应用还要处理 assets 抽取、
  版本选择、原子升级和多用户/多实例路径隔离，复杂度明显上升。标准库落到
  可写目录后，也不再享有签名 `nativeLibraryDir` 的只读与随包完整性。APK
  内的 asset 本身不能直接充当 `getpath` 期望的扁平相邻 zip landmark；若坚持
  用 zip，仍需解压或额外的路径/补丁。综合维护成本高于随包方案，因此不采用。

## 后果（Consequences）

### 正面

- 搜索插件开箱可用：无需 root、Termux 或运行期下载，安装 APK 即获得确定的
  Python 3.13 环境。
- 解释器、标准库与扩展模块随签名 APK 分发，版本可复现，设备间行为一致。
- `pythonExecutablePath` 自愈迁移与有界自检降低了更新、重装后的“搜索突然
  失效”概率，并给出可诊断的运行时状态。
- 静态链接减少动态依赖面，产物只依赖 bionic 系统库。

### 负面

- APK 体积明显增大：每个 ABI 都要携带解释器与标准库归档，发布物按 ABI
  拆分后仍比不带 Python 时大。
- CI 复杂度上升：CPython 需交叉编译、打补丁并验证静态模块、冻结
  `getpath` 与标准库 zip；缓存键必须包含 Python 版本与 OpenSSL 等依赖版本，
  运行时 recipe 代数只用于失效 Python 阶段与最终产物（依赖前缀键不含它，
  以免仅改 Python 补丁时重建 Qt/Boost/OpenSSL 等），改动构建参数或补丁时
  需同步失效相应缓存，构建时间也更长。
- 第三方插件能力受限：没有 `pip`/`site-packages`/`lib-dynload`，插件只能
  使用随包标准库和静态模块；依赖第三方 Python 包或系统外部程序的插件无法
  工作。
- 安全更新由项目自行承担：CPython、OpenSSL、bzip2、liblzma 的 CVE 修复需要
  重新构建并发布 APK，不能依赖系统更新。
- 上游演进需要持续跟进：qBittorrent 改动 `nova2.py` 或搜索 API 时，构建期
  补丁会故意失败，需要人工复核并调整。
- 仍需真机验证：CI 能证明编译与打包，但不能证明所有设备、所有插件都能实际
  搜索。

## 兼容性 / 隐私 / 安全 / 运维

- **兼容性**：面向 `minSdk 26` 与三个 ABI（`arm64-v8a`、`armeabi-v7a`、
  `x86_64`）；解释器按 Android API 24 目标构建。引擎升级若改变最低 Python
  版本或搜索调用方式，必须重新评估本 ADR。用户手工设置的
  `pythonExecutablePath` 不会被覆盖。
- **隐私**：运行时完全本地，不在启动或搜索时下载解释器；自检只读取本地
  文件并运行导入探针。插件由用户安装，其代码以应用 UID 运行，可能访问
  网络与本地文件，应只使用可信来源。
- **安全**：只执行签名 APK 内由安装器解压的 `nativeLibraryDir` 文件，避免
  可写目录执行；静态链接缩小动态依赖面；为子进程导出系统 CA 证书
  （`SSL_CERT_FILE`）以支持 TLS。插件是第三方代码，不具备额外沙箱；需关注
  CPython/OpenSSL 漏洞并及时重建。
- **运维**：CI 负责交叉编译与产物校验；每次修改 CPython 构建 recipe、
  补丁或 OpenSSL 参数都要更新运行时版本标识以失效缓存。CPython 或依赖升级
  时同步更新 `NOTICE.md` 与 `app/src/main/assets/licenses/` 中的许可文本。
  发布前检查每个 ABI 的 APK 都含解释器与标准库负载。

## 验证（Verification）

- **已完成**：CPython 3.12 初版在 GitHub Actions 上完成了三个 ABI 的交叉
  编译与打包验证（解释器与标准库产物存在、APK 负载检查）。这只证明当时的
  构建流水线可运行，**不能**证明 3.13 或 `exec_prefix` 补丁正确。
- **已完成**：CPython 3.13.15 + `getpath` `exec_prefix` 补丁版本的 GitHub CI
  构建与打包检查——三个 ABI 的 qbt-nox 作业和 Android APK 构建全部通过，
  包括产物内容检查、APK 内解释器/标准库负载检查与签名检查。该结果证明当前
  配方能编译并产出符合打包约定的 APK，但**不能**替代真机运行验证。
- **待完成**：真机验证——安装 APK 后自检达到 `AVAILABLE`，安装官方搜索
  插件并执行真实搜索，验证插件安装/更新/保存，确认不再出现 `/dev/shm`
  相关错误，并检查解释器 `exec_prefix` 解析日志中没有 “Could not find
  platform dependent libraries” 一类警告；至少覆盖一台 arm64 设备与一个
  最低支持版本附近的系统。
- **明确未验证 / 不声称**：未完成完整真机验证；未证明全部官方或第三方插件
  兼容；未覆盖所有 OEM、Android 版本与 32 位设备。

## 参考资料（References）

项目文件：

- `app/src/main/java/io/github/xixka/qbittorrent/qbt/PythonRuntime.kt`
- `app/src/main/java/io/github/xixka/qbittorrent/qbt/NoxConfig.kt`
- `app/src/main/java/io/github/xixka/qbittorrent/qbt/LocalEngineManager.kt`
- `app/src/main/java/io/github/xixka/qbittorrent/ui/search/SearchRuntimeUi.kt`
- `app/src/main/java/io/github/xixka/qbittorrent/api/QBExceptions.kt`
- `.github/scripts/build-qbt-nox-bionic.sh`
- `.github/workflows/android.yml`
- `NOTICE.md`
- `app/src/main/assets/licenses/`

上游文档与源码：

- qBittorrent 搜索插件生态：
  https://github.com/qbittorrent/search-plugins/wiki
- 搜索插件使用说明：
  https://github.com/qbittorrent/search-plugins/wiki/How-to-use-search-plugins
- qBittorrent WebUI API：
  https://github.com/qbittorrent/qBittorrent/wiki/WebUI-API-(qBittorrent-5.0)
- CPython 3.13 `getpath`：
  https://github.com/python/cpython/blob/3.13/Modules/getpath.py
- CPython `-I` 隔离模式：
  https://docs.python.org/3.13/using/cmdline.html#cmdoption-I
- CPython 许可：
  https://docs.python.org/3/license.html
- Android 应用清单 `extractNativeLibs`：
  https://developer.android.com/guide/topics/manifest/application-element#extractNativeLibs
- Android 10 应用数据执行限制（W^X）：
  https://developer.android.com/about/versions/10/behavior-changes-10#execute-app-data
- OpenSSL 许可：
  https://www.openssl.org/source/license.html
- 固定引擎的 Python 版本与调用方式：
  https://github.com/c0re100/qBittorrent-Enhanced-Edition/blob/07dd446f6a654187c5e24f6156bc934b4c6b8110/src/base/utils/foreignapps.h
- 固定引擎的搜索子进程调用：
  https://github.com/c0re100/qBittorrent-Enhanced-Edition/blob/07dd446f6a654187c5e24f6156bc934b4c6b8110/src/base/search/searchhandler.cpp
- 固定引擎的 `nova2.py`：
  https://github.com/c0re100/qBittorrent-Enhanced-Edition/blob/07dd446f6a654187c5e24f6156bc934b4c6b8110/src/searchengine/nova3/nova2.py
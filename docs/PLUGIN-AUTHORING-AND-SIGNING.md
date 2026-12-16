# 插件包：制作、体检、签名与发布手册

> 能力补齐 WP18（2026-12-17）。给 minion 做插件包的作者、负责内网签发的管理员看。
> 这里的命令在开发机上实测过（`PluginSigningHandbookTest` 照本手册的原文跑 openssl；`PluginValidatorTest`、`PluginValidateCliTest` 跑体检）。
> **没有实测的**：企业真实的签发流程、内网 Win7、内网机器上的 openssl 版本差异；打包脚本 `plugins/build_offline_plugins.py` 本轮没有运行（规则对齐靠逐条对照，见第 2 节的表）。

一个插件包要过三道关：**装不装得上**（minion 自己的包校验）、**合不合打包脚本的规矩**、**装上去之后会怎样**（会不会有东西被跳过、哪些要先批准）。
`minion plugin validate` 一次把三道关都走一遍，不安装、不执行任何脚本、不连接任何服务。签了名的包再由 minion 在安装时验签。

## 1. 最小模板

仓库里有一个入库的 golden 包，照它起步：`src/test/resources/plugin-golden/golden-demo/`。它是一个最小的合规包，技能、命令、子代理、脚本工具、Hook、数据目录声明各一样。

```text
golden-demo/                       目录名 = plugin.json 里的 name
├── .minion-plugin/
│   └── plugin.json                manifest（必须）
├── skills/greet/SKILL.md          技能：frontmatter 要有 name、description
├── commands/hello.md              命令：frontmatter 要有 description（argument-hint 可选）；正文里用 $ARGUMENTS 放参数
├── agents/reviewer.md             子代理：frontmatter 要有 name、description（tools 是工具白名单）
├── tools/stamp.json               脚本工具声明
├── scripts/stamp.cmd              脚本工具的入口（runtime=cmd；也认 python / powershell / bash）
├── scripts/hello.cmd              Hook 用的脚本
└── hooks/hooks.json               Hook（结构和项目的 cc-hooks.json 相同）
```

`plugin.json`：

| 字段 | 要不要 | 说明 |
|---|---|---|
| `name` | 必须 | 和目录名一致（打包脚本和体检都查） |
| `version` | 必须 | `X.Y.Z`，可带 `-预发布`；不省略段、没有前导零（minion 装包时认得更宽，打包脚本只认这个） |
| `description` | 建议 | 一句话用途 |
| `author` `homepage` `repository` `license` `keywords` | 可选 | 元数据，minion 只认不用 |
| `apiVersion` | 建议 | 按哪一代插件 API 写的，现在写 `"1"`；不写 = 旧包 |
| `minionVersion` | 建议 | 要的宿主版本：`2.4.25`、`^2.4.0`、`>=2.4.25 <3`、`2.4.x`。给新 API 写的插件要同时写它 |
| `permissions` | 有可执行能力就写 | `{ "fsRead": ["workspace"], "fsWrite": ["workspace"], "exec": true, "network": [], "mcp": false }`——进批准材料和信任指纹；它和包里的东西矛盾时（声明 `exec:false` 却带脚本、`fsWrite:[]` 却有不只读的工具……）那一条会被跳过 |
| `pluginData` | 要存状态就写 | `true`：装载时发放 `<程序目录>/.minion/plugins/data/<插件名>/`，脚本 / Hook / stdio MCP 经环境变量 `MINION_PLUGIN_DATA` 拿到。**不要往插件目录里写文件**（那是只读的版本缓存，写了健康检查就报摘要不一致） |
| `userConfig` | 可选 | 用户配置声明（类型、必填、敏感、默认值、枚举、正则……）；敏感项的值只进密钥库 |
| `dependencies` | 可选 | 依赖的别的插件：`{ "名": "版本要求" }`（版本要求的写法同 `minionVersion`，也认 `*` / `latest`）。体检先查写法，再对着**这台机器**的已安装插件和登记的市场解析一遍——缺的、版本不满足的、循环依赖都报不合格（在这里装不上；只读，不安装） |
| `mcpServers` | 可选 | 插件带来的 MCP 服务；stdio 的 `env` 里可以用 `${userConfig.键}` 引用配置 |
| `integrity` | 发布前生成 | 打包脚本写；不要手改 |
| `lspServers` `statusLine` | **不要写** | 这个 minion 没有它们的执行接线，写了装不上（`plugin.unsupported`） |

脚本工具声明（`tools/<名>.json`）：

```json
{
  "name": "stamp",
  "description": "给模型看的用途说明",
  "runtime": "cmd",
  "entry": "scripts/stamp.cmd",
  "readOnly": false,
  "highRisk": true,
  "timeoutSeconds": 30,
  "parameters": {
    "type": "object",
    "properties": { "name": { "type": "string", "description": "写进标记的名字" } },
    "required": ["name"]
  }
}
```

- `readOnly: false`（会写东西）的工具必须 `highRisk: true`——打包脚本的规矩；只读的工具写 `readOnly: true`。
- 一个插件的 `tools/` 下最多 16 个声明；`name` 以字母开头，只含字母、数字、下划线，不超过 40 个字符。
- Hook 的 `timeout` 单位是**毫秒**（100 到 600000）；写错单位整份 `hooks.json` 无效，这个插件的 Hook 一条都不接。
- 插件命令正文里放参数用 `$ARGUMENTS`。**不要写 `${ARGUMENTS}`**——minion 只认前一种，后一种会原样发给模型、参数跟在正文后面（golden 包第一版就这么写错过，体检会报）。

## 2. 打包与体检

### 2.1 打包

在源码仓库根目录执行（Python 3.7+，只用标准库）：

```bash
python plugins/build_offline_plugins.py
```

它先校验、再重写 `integrity`、最后打 zip，输出在 `dist/minion-plugins/`（`<插件名>-<版本>.zip` 和 `SHA256SUMS.txt`）。

### 2.2 体检

```text
minion plugin validate <插件目录|.zip>
```

- 体检通过退出码 0，不通过 1；结论打在标准输出上，一句一行。
- 做三件事：① 同一道包校验（manifest、符号链接、Python 字节码缓存、integrity、数字签名、`userConfig` / `pluginData` 声明、宿主 / API 契约、依赖声明——先查写法，再对着这台机器的已安装插件和登记的市场解析一遍，只读）；离线包走安装器同一个解压例程（路径穿越、重名、大小上限一个口径）。② 打包脚本的规矩（下表）。③ 在临时目录里用真实的装载器空跑一遍——信任库是空的，所以可执行能力都列成「装上去之后要先批准」，装载时会跳过什么都照实报。
- 空跑只在临时目录里写东西（必填的用户配置用占位值代填、数据目录），跑完即删；程序目录下的安装、配置、信任库一概不碰。
- 输出里不出现敏感值：用户配置只列配置项的名字和类型，脚本工具 / MCP 的 `env`、`headers` 只出现名字。
- 报告里有一行**包级 SHA-256**（装机后记进 `plugins-lock.json` 的那一个）：验收报告、机器之间核对用。三个内网包在开发机上的验收报告见 `docs/superpowers/specs/2026-12-13-内网插件包验收报告.md`。

### 2.3 打包脚本和体检的规则对照（改一边要改另一边）

| 规则 | 打包脚本（`validate_plugin`） | 体检（`PluginValidator.authorProblems`） |
|---|---|---|
| 目录名 = `manifest.name` | 查 | 查（离线包把 plugin.json 放在压缩包根上时没法比，不查） |
| 版本号 `X.Y.Z` | 查 | 查 |
| `tools/*.json` 最多 16 个 | 查 | 查（装载器自己也查） |
| `name` / `runtime` / `entry` / `parameters` / `required` | 查 | 查 |
| `readOnly: false` 须 `highRisk: true` | 查 | 查 |
| 技能、子代理的 frontmatter 有 `name`、`description`；命令的有 `description` | 查 | 查 |
| 符号链接、`__pycache__`、`.pyc` | 查 | 包校验查 |
| `integrity` 覆盖全部文件 | 打包时生成 | 包校验查 |
| Hook / MCP 结构、权限声明、命令名字符、宿主 / API 契约、`userConfig` / `pluginData` 声明 | 不查 | 空跑和包校验查 |
| 命令正文的参数占位符是 `$ARGUMENTS`（不是 `${ARGUMENTS}`） | 不查 | 查 |

体检比打包脚本查得多（它是 minion 装包时真正的规则）；打包脚本的那几条在体检里逐条对齐，测试 `PluginValidatorTest.theBuildScriptsRulesAreMirroredOneByOne` 守着。

### 2.4 integrity 证明什么

`integrity` 是「包里每个文件的 SHA-256 清单」。装上去之后文件被改过，健康检查就报「SHA-256 不匹配」。
**它只证明包里的内容和清单一致，不证明是谁发布的**——谁都能改了文件再重算清单。要证明发布者，得有数字签名（第 3 节）。
`plugins.requireSignature=false`（出厂值）时不强制验签：没签名的包照样装，体检里会提醒一句；企业流程跑通之后再单独启用 `true`。

## 3. 签名（企业）

签名盖住的是 `plugin.json` 的原始字节；`integrity` 清单盖住其余文件——所以**带签名的包必须同时带 `integrity`**，缺一装不上。

### 3.1 钥匙的保管

- 私钥只存在管理员的**离线**机器上，文件权限只给管理员。**私钥不得放仓库、插件 ZIP、日志，也不得贴进和模型的对话。**
- 公钥不是秘密：下发到每台 minion 机器的 `<程序目录>/.minion/trusted-keys/`（每个文件一把，`.pub` 或 `.pem`，X.509 SubjectPublicKeyInfo 的 DER 或 PEM 都行）。任意一把验得过就算通过。
- 私钥要备份（加密的离线介质）；丢了就只能换钥重签全部包。

### 3.2 命令

在内网管理员机器上做（openssl；下面四条是测试照着跑的原文）。私钥单独放在一个目录里，**不要拷进包目录**；签名时把 `-sign` 后面写成私钥的真实路径（下面的写法假定私钥就在当前目录）。

```bash
# 1. 生成私钥（RSA 3072）
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out vendor-2027.pem

# 2. 导出公钥，下发到每台 minion 的 <程序目录>/.minion/trusted-keys/
openssl pkey -in vendor-2027.pem -pubout -out vendor-2027.pub
```

在**插件包目录**里做（先把 `integrity` 封好、`plugin.json` 定稿——签完再改 `plugin.json`，签名就失效，要重签）：

```bash
# 3. 签 plugin.json
openssl dgst -sha256 -sign vendor-2027.pem -out .minion-plugin/signature.sig .minion-plugin/plugin.json

# 4. 用公钥验一遍
openssl dgst -sha256 -verify vendor-2027.pub -signature .minion-plugin/signature.sig .minion-plugin/plugin.json
```

然后用 minion 自己确认一遍（会报「数字签名验过了（公钥 vendor-2027.pub）」）：

```text
minion plugin validate <插件目录|.zip>
```

签完再把整个目录打成 zip。签名文件 `.minion-plugin/signature.sig` 是签名的 DER 原始字节（Base64 文本、minion 也认）。

### 3.3 启用强制验签

企业流程跑通之后，在 `config.properties` 里写 `plugins.requireSignature=true`（或由企业策略下发）：没有受信公钥签名的包一律不装、不装载；
签了名却验不过的包（被改过、公钥被撤销）无论强不强制验签都按被篡改处理。

### 3.4 轮换

1. 在管理员机器上生成新私钥、导出新公钥（第 1、2 步，换个名字，如 `vendor-2028`）。
2. **先下发新公钥**：每台 minion 的 `trusted-keys/` 里新、旧两把公钥并存。
3. 新发布的包用新私钥签（第 3 步）。已装的旧包不用动——旧公钥还在，照常验得过。
4. 确认每台机器都有新公钥之后，再从各机器的 `trusted-keys/` 里删掉旧公钥。此后只用旧钥签的包验不过。

### 3.5 撤销

私钥泄露或不再可信时：从每台 minion 的 `trusted-keys/` 里删掉那把公钥——这就是撤销。只用它签过的包全部变成「插件包的数字签名无效」，装不上、不装载；要用这些包就得换钥重签、重新下发。
撤销靠的是删公钥，没有吊销列表，也没有有效期。

## 4. 发布前对照

1. `minion plugin validate <目录|.zip>` 通过（不合格 0 处；「提醒」逐条看过）。
2. `integrity` 覆盖了包里的全部文件（打包脚本生成；体检没提醒「没有 integrity 清单」）。
3. 需要签名的环境：按第 3 节签了名，`minion plugin validate` 报「数字签名验过了」。
4. 体检列出的「可执行能力」和你要用户批准的一致；`permissions` 声明和包里的东西不矛盾。
5. 技能 / 命令 / 子代理的说明是给模型看的，用真实材料试过触发和产物——**结构校验通过不等于质量验收通过**。
6. 私钥不在包里、不在仓库里、不在任何日志和对话里。
7. 记下体检报告里的包级 SHA-256（验收报告用；装机后和 `plugins-lock.json` 里的一致）。

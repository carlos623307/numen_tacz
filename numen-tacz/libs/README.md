# Numen 编译依赖（不随仓库分发）

这个目录里的 3 个 jar **只用于编译**（Gradle 里是 `compileOnly`，不会被打进本模组的 jar）。
它们属于第三方模组，**不随本仓库分发**，请自行获取后按下面的文件名放进来：

| 需要的文件 | 说明 | 从哪来 |
|---|---|---|
| `numen-forge-1.20.1-0.1.4.1-all.jar` | Numen 主体（Forge 1.20.1 版） | Numen 的发布页（CurseForge / Modrinth / 作者发布渠道） |
| `numen_api-0.1.4.1.jar` | Numen 的 API 模组 | Numen 发布包自带；若你的版本把 `numen_api` 以 jarJar 内嵌，可从 `numen-forge-…-all.jar` 的 `META-INF/jarjar/` 里取出 |
| `tacz-1.20.1-1.1.8-hotfix.jar` | 永恒枪械工坊：零（TACZ） | TACZ 的发布页（CurseForge / Modrinth） |

> 版本对应关系写在 `src/main/resources/META-INF/mods.toml` 里：
> Minecraft `1.20.1`、Forge `≥47`、`numen` / `numen_api` `≥0.1.4.1`、`tacz` `≥1.1.8`。
> 换 Numen / TACZ 版本时，请同步确认这个目录里的文件名和 `build.gradle` 的 `dependencies` 一致。

## 构建

```bash
# 需要 JDK 17 + Gradle 8.5
cd numen-tacz
gradle build --console=plain
# 产物：build/libs/numen_tacz-0.1.0.jar
```

## 网络问题

`gradle.properties` 里的代理配置默认是**注释掉的**（那是原作者的本地代理，不能提交）。
如果你在国内首次下载依赖很慢，可以临时取消注释并改成自己的端口：

```properties
systemProp.http.proxyHost=127.0.0.1
systemProp.http.proxyPort=7897
systemProp.https.proxyHost=127.0.0.1
systemProp.https.proxyPort=7897
```

**改完不要把 `gradle.properties` 的代理行提交上去**，否则别人 clone 下来会因为连不上 `127.0.0.1:7897` 直接构建失败。

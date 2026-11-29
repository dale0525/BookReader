---
name: upstream-sync
description: 合并 upstream（HapeLee/legado-with-MD3）到本 fork 时使用。也用于排查「合并后数据库崩溃」「覆盖安装撞 Room schema 校验」「上游把 fork 删掉的功能改回来了」「合并后某个修复点崩回去了」这类合并后遗症。
---

# 上游同步

`upstream` 指向 `HapeLee/legado-with-MD3`，fork 在 `main` 上累积自己的删除、改造与修复。合并时有几处必查，都不是冲突能提醒你的。

## 数据库版本号不能沿用上游的

fork 已把版本号发过版，同一版本号换了 schema，覆盖安装的用户会撞 Room 的 schema 校验。

1. 上游的 `AutoMigration` 顺延到「已发布的最高版本 + 1」，`AppDatabase.version` 同步改。
2. 跑 `:app:kspAppDebugKotlin` 重新生成 `app/schemas/…/<新版本>.json` 并提交。
3. 核对方式：拿新旧 schema 的 `entities` 对比，确认只多出预期的那几列。

漏了这一步的表现是覆盖安装直接崩在 `A migration from N to N-1 was required but not found`，或全新安装后某个字段恒为默认值。

## fork 修过的崩溃点会被上游重写静默冲掉

上游整体重写某个共享组件时，fork 在它内部加过的**防御性收敛**会跟着消失，而调用方一行没动——编译过、单测过、打包过，只有走到那条越界路径的用户会崩。

0.3.17 之前的 `06627371c` 在 `AppTabRow` 里把调用方传来的 `-1`（发现页停在榜单页时分类行没有选中项）收敛到合法下标，再用零宽指示器藏掉选中态。`888223876` 合并上游 118 个提交时 `AppTabRow` 被整体重写成多引擎分支，收敛逻辑没了，`-1` 被原样交给 material3 的 `ScrollableTabRow`——它在测量阶段无条件取 `tabPositions[selectedTabIndex]`，于是 `IndexOutOfBoundsException: Index -1 out of bounds for length 8`。上游没有、fork 才有的路径（内置源前几项是榜单档位、后面才是分类）才会触发，所以上游自己的 CI 也发现不了。

合并后除了校验脚本，再按 `git log --grep="^fix" --oneline --all` 扫一遍 fork 自己的修复提交，逐条确认修复仍在当前 HEAD 里（`git log --oneline --all -- <文件>` 看该文件被重写的那次提交是否吞掉了它）。凡是修复逻辑落在共享组件内部、调用方仍可能传入非法值的，合并后跑一次对应的测试类；没有测试守着的，先补测试再合并。

## fork 删掉的功能会被静默改回来

上游对同一功能的后续提交会以 modify/delete 冲突出现，这部分好处理。真正的坑是同一批改动里**与功能无关的钩子**（按钮池条目、Intent、Effect、菜单项）被自动合并静默留下：

- 轻则编译期才暴露；
- 重则编译通过，但留下一个点了没反应的入口。

最坏的一档是**导航 entry 被注册两次**：编译、单测、打包全过，装机后冷启动直接崩。navigation3 的 `EntryProviderScope` 不允许同一个 `NavKey` 注册两个 entry，组装导航图时抛 `IllegalArgumentException: An \`entry\` with the same \`clazz\` has already been added`。0.3.13 就是这么崩的——upstream 带入的播放页 entry 和 fork 自己的那份同时留在 `MainNavGraph.kt` 里，R8 混淆后的栈只看得出 `MainActivity.z` 与一堆 `q3.d`，认不出是路由问题，且与机型无关。

合并后除跑校验脚本，再扫一次全仓 entry 唯一性：

```bash
grep -rhno "entry<[A-Za-z0-9_]*>" --include=*.kt app/src/main \
  | sed -E 's/.*entry<([A-Za-z0-9_]*)>/\1/' | sort | uniq -c | awk '$1>1'
```

无输出才算通过。这类重复 `check-fork-deletions.sh` 发现不了——它查路径与关键词，而这里两个 entry 都在同一个现存文件里。

合并裁定完、提交前跑一次校验脚本，它会查三类情况：已删路径重新出现、已删功能的特征关键词有新命中、最新 schema 里含已删的表。

```bash
./scripts/check-fork-deletions.sh
```

脚本只报告不改代码——自动删文件在误判时会静默破坏构建，报告误判只是多看一眼。发现新项就人工处理，并把新规则补进脚本的 `DELETED_PATHS` 或 `check_keyword` 调用。

## 上游新测试会对着 fork 已删的实现断言

上游把契约测试一起带进来时，`compileAppDebugKotlin` 不会报错——测试源码不在该任务的编译范围内，要跑 `compileAppDebugUnitTestKotlin` 才暴露。两类失效各有判法：

- **引用了 fork 已删的符号**：如 `fullscreenOrientationOrNull` 只存在于上游播放器引擎。整个测试文件删掉，别为它恢复生产代码。
- **引用了 fork 不存在的文件路径**：测试用 `sourceOf("io/legado/app/ui/main/explore/ExploreScreen.kt")` 这类路径找源码，fork 侧对应实现搬到了别处或形态不同。先确认该路径在 HEAD 与 fork 里都没有（`git cat-file -e HEAD:<path>`），再摘掉测试里与该路径相关的断言、常量与 ID 表；同文件其余断言（落在 fork 真实存在的路径上）保留。

判据是「这条断言在 fork 上根本无对象」，不是「测试红了就删测试」。删完把文件的类注释一起改——留着描述已不存在页面的注释，下轮会有人照着它去补。

## 基准线由 merge 自己维护

合并提交的第二个父提交就是上游基准线，`git merge-base HEAD upstream/main` 会算出同一个提交，下次合并只带入基准线之后的提交。**所以同步只能用 `git merge`**：`cherry-pick` 和 `rebase` 不产生基准线，下次会把同样的改动再拉一遍。

## 验收

`verifyConfigArchitecture` 必须过——它拦的正是 `data/`、`domain/` 反向 import UI 配置、`ui/` 里乱加 DAO 依赖这类合并时最容易带回来的架构漂移。再跑一次 `assembleAppDebug`，最后在模拟器上装一次确认数据库迁移没崩。

`compileAppDebugKotlin` 过不代表测试源码能编译，合并后另跑一次 `:app:compileAppDebugUnitTestKotlin`。

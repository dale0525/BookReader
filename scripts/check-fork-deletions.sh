#!/usr/bin/env bash
# 校验 fork 主动删除的上游功能有没有被重新合并回来。
#
# 用法：在合并裁定完、提交前运行。
#   ./scripts/check-fork-deletions.sh          # 检查工作区
#   ./scripts/check-fork-deletions.sh --staged # 检查暂存区
#
# 只报告，不改代码。退出码 1 表示有需要处理的项。

set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

FAIL=0
report() { printf '  %s\n' "$1"; FAIL=1; }

echo "== 1. 已删除路径是否重新出现 =="
# fork 主动删除的目录/文件。上游把它们加回来时，这里会命中。
DELETED_PATHS=(
  "app/src/main/java/io/legado/app/data/repository/manga/translation"
  "app/src/main/java/io/legado/app/feature/manga/translation"
  "app/src/main/java/io/legado/app/domain/model/TranslationConstants.kt"
  "app/src/main/java/io/legado/app/domain/model/TranslationModels.kt"
  "app/src/main/java/io/legado/app/domain/model/TranslationResultPreviewParser.kt"
  "app/src/main/java/io/legado/app/domain/model/TranslationDictionaryPolicy.kt"
  "app/src/main/java/io/legado/app/domain/model/PartialTranslationAssembler.kt"
  "app/src/main/java/io/legado/app/domain/gateway/TranslationSettingsGateway.kt"
  "app/src/main/java/io/legado/app/domain/gateway/TranslationCacheGateway.kt"
  "app/src/main/java/io/legado/app/domain/usecase/TranslateChapterUseCase.kt"
  "app/src/main/java/io/legado/app/domain/usecase/AiChatGenerationUseCase.kt"
  "app/src/main/java/io/legado/app/model/translation"
  "app/src/main/java/io/legado/app/ui/config/labConfig"
  "app/src/main/java/io/legado/app/ui/config/translation"
  "app/src/main/java/io/legado/app/ui/ai/chat"
  "app/src/core"
  "app/src/full"
  "app/src/testFull"
  "app/src/androidTestFull"
  "app/src/main/assets/manga-vision"
  # R1a：Android 系统 TTS、HTTP 脚本 TTS 与七家旧云 TTS 供应商已删除
  "app/src/main/java/io/legado/app/help/TTS.kt"
  "app/src/main/java/io/legado/app/service/TTSReadAloudService.kt"
  "app/src/main/java/io/legado/app/service/SystemTtsSpeechWindow.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/SystemTtsFileSynthesizer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/SystemTtsVoiceCatalog.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/HttpTtsAudioSynthesizer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/HttpTtsEmotionMapper.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/HttpTtsSynthesisLimiter.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/OpenAiCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/GeminiCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/MimoCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/AzureSpeechCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/AlibabaCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/AwsPollyCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/VolcengineCloudTtsProvider.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/CharacterPerformanceInstructionBuilder.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/CloudTtsRoleInstructionMapper.kt"
  "app/src/main/java/io/legado/app/help/readaloud/speech/HttpTtsCatalogExporter.kt"
  "app/src/main/java/io/legado/app/help/readaloud/speech/HttpTtsCatalogParser.kt"
  "app/src/main/java/io/legado/app/data/repository/HttpTtsRepository.kt"
  "app/src/main/java/io/legado/app/data/repository/HttpTtsEngineRepository.kt"
  "app/src/main/java/io/legado/app/domain/gateway/HttpTtsEngineGateway.kt"
  "app/src/main/java/io/legado/app/domain/model/readaloud/HttpTtsCatalogDraft.kt"
  "app/src/main/java/io/legado/app/domain/model/readaloud/SystemTtsVoiceConfig.kt"
  "app/src/main/java/io/legado/app/domain/usecase/SyncHttpTtsCatalogUseCase.kt"
  "app/src/main/java/io/legado/app/ui/association/ImportHttpTtsDialog.kt"
  "app/src/main/java/io/legado/app/ui/association/ImportHttpTtsViewModel.kt"
  "app/src/main/assets/defaultData/httpTTS.json"
  "app/src/main/res/xml/pref_config_aloud.xml"
  # R1b：变声器、BGM、老式符号/正则角色/胶囊皮肤与冗余声音池已删除
  "app/src/main/java/io/legado/app/help/readaloud/cast/AiSceneAssignUseCase.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/BgmPoolStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/BgmPoolTransfer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/BgmSceneStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/CastCapsuleStyleStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/CastPoolModels.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/CastRenderOptions.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/CastSyntaxStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/RegexCastRuleStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/RegexCastSplitter.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/RegexCastTransfer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/VoicePoolStore.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/VoicePoolTransfer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/cast/CastAvatarCache.kt"
  "app/src/main/java/io/legado/app/help/readaloud/effect"
  "app/src/main/java/io/legado/app/help/readaloud/playback/ReadAloudBgmPlayer.kt"
  "app/src/main/java/io/legado/app/help/readaloud/playback/ReadAloudEffectPlayer.kt"
  "app/src/main/java/io/legado/app/feature/reader/core/cast/CastCapsuleGeometry.kt"
  "app/src/main/java/io/legado/app/feature/reader/core/cast/CastCapsuleStyle.kt"
  "app/src/main/java/io/legado/app/domain/model/readaloud/VoicePool.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/BgmPoolContract.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/BgmPoolScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/BgmPoolViewModel.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/CastCapsuleStyleScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/CastPoolTree.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/CastPoolWidgets.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/MultiRoleRecognitionScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/MultiRoleRecognitionViewModel.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/MultiRoleRuleContract.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/MultiRoleRuleViewModel.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/RegexCastRuleContract.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/RegexCastRuleScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/RegexCastRuleViewModel.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/VoiceEffectContract.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/VoiceEffectScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/VoiceEffectViewModel.kt"
  "app/src/main/java/io/legado/app/ui/book/readaloud/cast/VoicePoolScreen.kt"
  "app/src/main/java/io/legado/app/ui/book/read/sheet/BgmSceneSheet.kt"
  "app/src/main/java/io/legado/app/ui/book/read/sheet/BgmSceneTableSheet.kt"
  "app/src/main/java/io/legado/app/ui/book/read/sheet/ReadAloudCastSheet.kt"
  "app/src/test/java/io/legado/app/feature/reader/core/cast/CastCapsuleGeometryTest.kt"
  "app/src/test/java/io/legado/app/help/readaloud/cast/RegexCastRuleStoreCompileTest.kt"
  "app/src/test/java/io/legado/app/help/readaloud/cast/RegexCastSplitterTest.kt"
  "app/src/test/java/io/legado/app/help/readaloud/cast/VoicePoolTransferMultiTtsTest.kt"
  "app/src/test/java/io/legado/app/help/readaloud/cast/VoicePoolTransferTtsServerTest.kt"
  "app/src/test/java/io/legado/app/help/readaloud/effect/VoiceEffectAudioSpeedLimitTest.kt"
)

for p in "${DELETED_PATHS[@]}"; do
  [ -e "$p" ] && report "重新出现：$p"
done

echo "== 2. 已删除功能的特征关键词是否有新命中 =="
# 关键词 -> 说明。命中即说明钩子被静默合并回来。
# 排除清单里保留的自有功能（听书角色分配用 AiCast*，段评气泡用 Bubble*）。
# 默认排除数据库迁移里的 DeleteTable 删除语句；注释剥离由下面的整文件词法扫描完成：
# 保留字符串字面量（含 https:// 与引号内 //）并跟踪跨行块注释，避免只在注释里提及被误报、
# 也避免行尾注释吞掉同一行的真实代码。
DEFAULT_EXCLUDE='DeleteTable'

# 整文件扫描：在保留字符串的前提下剥离 Kotlin 行注释/跨行块注释（支持嵌套）与 XML 注释，
# 再逐行匹配关键词。输出 `path:line:原始行`，每个关键词最多 5 条。
scan_hits() {
  local mode="$1" kw="$2" exclude="$3"
  shift 3
  python3 - "$mode" "$kw" "$exclude" "$@" <<'PY'
import os
import re
import sys

mode, kw, exclude = sys.argv[1], sys.argv[2], sys.argv[3]
paths = sys.argv[4:]

def posix_to_python(pattern):
    return (pattern
            .replace('[:alnum:]', 'A-Za-z0-9')
            .replace('[:alpha:]', 'A-Za-z')
            .replace('[:digit:]', '0-9')
            .replace('[:space:]', r'\s'))

rx = re.compile(posix_to_python(kw)) if mode == 'ere' else None
exclude_rx = re.compile(exclude) if exclude else None

def strip_kotlin(text):
    out = []
    i = 0
    n = len(text)
    # 词法上下文栈：normal / string / raw / template；template 帧带花括号深度。
    stack = [{'type': 'normal'}]
    comment_mode = None  # 'line' | 'block'
    block_depth = 0
    in_char = False
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ''
        if comment_mode == 'line':
            if c == '\n':
                out.append('\n')
                comment_mode = None
            i += 1
            continue
        if comment_mode == 'block':
            if c == '/' and nxt == '*':
                block_depth += 1
                i += 2
                continue
            if c == '*' and nxt == '/':
                block_depth -= 1
                i += 2
                if block_depth == 0:
                    comment_mode = None
                continue
            if c == '\n':
                out.append('\n')
            i += 1
            continue
        if in_char:
            out.append(c)
            i += 1
            if c == '\\' and i < n:
                out.append(text[i])
                i += 1
                continue
            if c == "'":
                in_char = False
            continue
        ctx = stack[-1]['type']
        if ctx in ('normal', 'template'):
            if c == '/' and nxt == '/':
                comment_mode = 'line'
                i += 2
                continue
            if c == '/' and nxt == '*':
                comment_mode = 'block'
                block_depth = 1
                i += 2
                continue
            if c == '"':
                if text.startswith('"""', i):
                    out.append('"""')
                    stack.append({'type': 'raw'})
                    i += 3
                    continue
                out.append(c)
                stack.append({'type': 'string'})
                i += 1
                continue
            if c == "'":
                out.append(c)
                in_char = True
                i += 1
                continue
            if ctx == 'template' and c == '{':
                stack[-1]['depth'] += 1
                out.append(c)
                i += 1
                continue
            if ctx == 'template' and c == '}':
                out.append(c)
                i += 1
                stack[-1]['depth'] -= 1
                if stack[-1]['depth'] == 0:
                    stack.pop()
                continue
            out.append(c)
            i += 1
            continue
        if ctx == 'string':
            if c == '\\' and i + 1 < n:
                out.append(c)
                out.append(text[i + 1])
                i += 2
                continue
            if c == '"':
                out.append(c)
                stack.pop()
                i += 1
                continue
            if c == '$' and nxt == '{':
                out.append('${')
                stack.append({'type': 'template', 'depth': 1})
                i += 2
                continue
            out.append(c)
            i += 1
            continue
        # raw 字符串：支持模板，并按「连续 >=3 个引号时前 run-3 个作内容、后 3 个闭串」处理结束引号串。
        if c == '$' and nxt == '{':
            out.append('${')
            stack.append({'type': 'template', 'depth': 1})
            i += 2
            continue
        if c == '"':
            run = 1
            while i + run < n and text[i + run] == '"':
                run += 1
            if run >= 3:
                content = run - 3
                if content:
                    out.append('"' * content)
                out.append('"""')
                stack.pop()
            else:
                out.append('"' * run)
            i += run
            continue
        out.append(c)
        i += 1
    return ''.join(out)

def strip_xml(text):
    out = []
    i = 0
    n = len(text)
    while i < n:
        if text.startswith('<!--', i):
            end = text.find('-->', i + 4)
            if end == -1:
                chunk = text[i:]
                out.extend('\n' for ch in chunk if ch == '\n')
                break
            chunk = text[i:end + 3]
            out.extend('\n' for ch in chunk if ch == '\n')
            i = end + 3
        else:
            out.append(text[i])
            i += 1
    return ''.join(out)

def iter_files():
    for p in paths:
        if os.path.isdir(p):
            def on_walk_error(exc, root=p):
                sys.stderr.write(f'错误：遍历目录失败：{root}: {exc}\n')
                sys.exit(2)
            for root, dirs, files in os.walk(p, onerror=on_walk_error):
                dirs.sort()
                files.sort()
                for fn in files:
                    if fn.endswith(('.kt', '.xml')):
                        yield os.path.join(root, fn)
        elif os.path.isfile(p):
            yield p
        else:
            sys.stderr.write(f'错误：扫描路径不存在：{p}\n')
            sys.exit(2)

count = 0
for path in iter_files():
    try:
        with open(path, encoding='utf-8', errors='ignore') as f:
            text = f.read()
    except OSError as exc:
        sys.stderr.write(f'错误：读取文件失败：{path}: {exc}\n')
        sys.exit(2)
    if mode == 'fixed' and kw not in text:
        continue
    code = strip_xml(text) if path.endswith('.xml') else strip_kotlin(text)
    orig_lines = text.split('\n')
    code_lines = code.split('\n')
    for idx, line in enumerate(code_lines):
        if mode == 'ere':
            if rx.search(line) is None:
                continue
        elif kw not in line:
            continue
        orig = orig_lines[idx].rstrip('\r') if idx < len(orig_lines) else ''
        hit = f'{path}:{idx + 1}:{orig}'
        if exclude_rx and exclude_rx.search(hit):
            continue
        print(hit)
        count += 1
        if count >= 5:
            sys.exit(0)
PY
}

check_keyword() {
  local kw="$1" why="$2" extra_exclude="$3"
  local exclude="$DEFAULT_EXCLUDE"
  [ -n "$extra_exclude" ] && exclude="$DEFAULT_EXCLUDE|$extra_exclude"
  local hits status
  hits=$(scan_hits fixed "$kw" "$exclude" app/src)
  status=$?
  if [ "$status" -ne 0 ]; then
    printf '错误：扫描关键词 %s 失败（退出码 %s）。\n' "$kw" "$status" >&2
    exit "$status"
  fi
  [ -n "$hits" ] && { report "${why}（关键词 ${kw}）"; printf '%s\n' "$hits" | sed 's/^/    /'; }
}

# 使用 ERE 的关键词检查：避免 BSD grep 对 BRE \b 的兼容差异。
check_keyword_ere() {
  local kw="$1" why="$2" extra_exclude="$3"
  local exclude="$DEFAULT_EXCLUDE"
  [ -n "$extra_exclude" ] && exclude="$DEFAULT_EXCLUDE|$extra_exclude"
  local hits status
  hits=$(scan_hits ere "$kw" "$exclude" app/src)
  status=$?
  if [ "$status" -ne 0 ]; then
    printf '错误：扫描关键词 %s 失败（退出码 %s）。\n' "$kw" "$status" >&2
    exit "$status"
  fi
  [ -n "$hits" ] && { report "${why}（关键词 ${kw}）"; printf '%s\n' "$hits" | sed 's/^/    /'; }
}

check_keyword "ai_chat_conversations" "AI 聊天数据表被加回" ""
check_keyword "AiChatScreen"           "AI 聊天界面被加回" ""
check_keyword "LabSettingsGateway"     "实验室设置页被加回" ""
check_keyword "TranslationManager"     "章节翻译管理器被加回" ""
check_keyword "ToggleTranslation"      "翻译开关被加回" ""
check_keyword "TranslateChapterUseCase" "章节翻译用例被加回" ""
check_keyword "MangaLocalEngine"       "本地推理引擎被加回" "app/src/core|app/src/full"
check_keyword "MANGA_LOCAL_ENGINE"     "本地推理构建开关被加回" ""
# RSS 视频入口依赖上游播放器引擎，fork 用的是自研 VideoPlayScreen，不提供该入口。
check_keyword "RssReadMenuPlayVideo"   "RSS 阅读页视频入口被加回" ""
check_keyword "openRssArticle"         "RSS 视频改走上游播放器引擎" ""
# R1a：系统 TTS / HTTP 脚本 TTS / 七家旧云 TTS 供应商不得回流。
# 只匹配已删除的专属类型名，不匹配保留的 HttpTTS Room 实体/表、FishAudio 供应商或数据库迁移。
check_keyword "TTSReadAloudService"          "Android 系统 TTS 服务被加回" ""
check_keyword "SystemTtsSpeechWindow"        "系统 TTS 播放窗口被加回" ""
check_keyword "SystemTtsFileSynthesizer"     "系统 TTS 文件合成被加回" ""
check_keyword "SystemTtsVoiceCatalog"        "系统 TTS 音色目录被加回" ""
check_keyword "SystemTtsVoiceConfig"         "系统 TTS 音色配置被加回" ""
check_keyword "HttpTtsRepository"            "HTTP 脚本 TTS 仓库被加回" ""
check_keyword "HttpTtsEngineRepository"      "HTTP 脚本 TTS 引擎仓库被加回" ""
check_keyword "HttpTtsEngineGateway"         "HTTP 脚本 TTS 引擎网关被加回" ""
check_keyword "HttpTtsAudioSynthesizer"      "HTTP 脚本 TTS 合成器被加回" ""
check_keyword "HttpTtsEmotionMapper"         "HTTP 脚本 TTS 情绪映射被加回" ""
check_keyword "HttpTtsSynthesisLimiter"      "HTTP 脚本 TTS 限流器被加回" ""
check_keyword "SyncHttpTtsCatalogUseCase"    "HTTP 脚本 TTS 目录同步被加回" ""
check_keyword "ImportHttpTtsDialog"          "HTTP 脚本 TTS 导入对话框被加回" ""
check_keyword "ImportHttpTtsViewModel"       "HTTP 脚本 TTS 导入状态宿主被加回" ""
check_keyword "HttpTtsCatalogParser"         "HTTP 脚本 TTS 目录解析被加回" ""
check_keyword "HttpTtsCatalogExporter"       "HTTP 脚本 TTS 目录导出被加回" ""
check_keyword "OpenAiCloudTtsProvider"       "OpenAI 云 TTS 供应商被加回" ""
check_keyword "GeminiCloudTtsProvider"       "Gemini 云 TTS 供应商被加回" ""
check_keyword "MimoCloudTtsProvider"         "MiMo 云 TTS 供应商被加回" ""
check_keyword "AzureSpeechCloudTtsProvider"  "Azure 云 TTS 供应商被加回" ""
check_keyword "AlibabaCloudTtsProvider"      "阿里云 TTS 供应商被加回" ""
check_keyword "AwsPollyCloudTtsProvider"     "AWS Polly 云 TTS 供应商被加回" ""
check_keyword "VolcengineCloudTtsProvider"   "火山云 TTS 供应商被加回" ""
check_keyword "CharacterPerformanceInstructionBuilder" "旧角色表演指令被加回" ""
check_keyword "CloudTtsRoleInstructionMapper" "旧云 TTS 角色指令映射被加回" ""
# 旧 7 家云 TTS 的枚举/协议标识（不含会在 AI 模型配置里合法出现的 openai/gemini/mimo 通用词）。
check_keyword "OpenAiSpeech"                 "OpenAI 云 TTS 供应商枚举被加回" ""
check_keyword "GeminiTts"                    "Gemini 云 TTS 供应商枚举被加回" ""
check_keyword "CloudTtsProviderType.Mimo"    "MiMo 云 TTS 供应商被加回" ""
check_keyword "AzureSpeech"                  "Azure 云 TTS 供应商枚举被加回" ""
check_keyword "AlibabaCloud"                 "阿里云 TTS 供应商枚举被加回" ""
check_keyword "AwsPolly"                     "AWS Polly 云 TTS 供应商枚举被加回" ""
check_keyword "Volcengine"                   "火山云 TTS 供应商枚举被加回" ""
check_keyword "pref_config_aloud"            "朗读旧 XML 偏好页被加回" ""
# R1b：变声器 / BGM / 老式符号与正则角色 / 胶囊皮肤 / 冗余声音池不得回流。
# 旧表实体、DAO 与 AppDatabase 注册保留（零 Room 升版），所以只排除 data 下的旧表兼容定义。
R1B_DATA_EXCLUDE='app/src/main/java/io/legado/app/data/entities/|app/src/main/java/io/legado/app/data/dao/|app/src/main/java/io/legado/app/data/AppDatabase.kt'
check_keyword "VoiceEffect" "变声器模块被加回" "$R1B_DATA_EXCLUDE"
check_keyword "ReadAloudEffectPlayer" "变声器播放器被加回" ""
check_keyword "BgmPool" "BGM 池业务被加回" "$R1B_DATA_EXCLUDE"
check_keyword "BgmScene" "BGM 场景业务被加回" "$R1B_DATA_EXCLUDE"
check_keyword "ReadAloudBgmPlayer" "BGM 播放器被加回" ""
check_keyword "AiSceneAssignUseCase" "AI 配乐分配用例被加回" ""
check_keyword "RegexCastRule" "正则角色规则业务被加回" "$R1B_DATA_EXCLUDE"
check_keyword "RegexCastSplitter" "正则角色切分器被加回" ""
check_keyword "CastCapsuleStyle" "胶囊自定义皮肤被加回" ""
check_keyword "CastCapsuleGeometry" "胶囊自定义几何被加回" ""
check_keyword "CastSyntaxStore" "自定义标记符号配置被加回" ""
check_keyword "MultiRoleRecognition" "老式多角色识别被加回" ""
check_keyword "VoicePool" "角色声音池被加回" "$R1B_DATA_EXCLUDE|app/src/test/"
R1B_LEGACY_SWITCH_EXCLUDE='app/src/main/java/io/legado/app/constant/PreferKey.kt|app/src/main/java/io/legado/app/help/storage/BackupConfig.kt|app/src/test/java/io/legado/app/help/storage/BackupConfigSecurityTest.kt'
check_keyword "multiRoleCast" "multiRoleCast 开关被加回" "$R1B_LEGACY_SWITCH_EXCLUDE"
check_keyword "bgmAssign" "bgmAssign 开关被加回" "$R1B_LEGACY_SWITCH_EXCLUDE"
check_keyword "menu_insert_bgm" "阅读选择菜单 BGM 插入入口被加回" ""
check_keyword "SCENE_CONTRACT_ID" "旧背景音乐场景预设常量被加回" ""
check_keyword "RoleCast" "老式 RoleCast 行内渲染被加回" "$R1B_LEGACY_SWITCH_EXCLUDE"
check_keyword "CastRenderOptions" "角色渲染配置被加回" ""
check_keyword "CastPoolModels" "旧声音池模型被加回" ""
check_keyword "CastAvatarCache" "角色头像缓存被加回" ""
# 系统 TTS API 本身不得被直接引入/构造（注释行已由 DEFAULT_EXCLUDE 排除，本脚本不在 app/src 内）。
check_keyword_ere 'android\.speech\.tts\.TextToSpeech' "直接依赖 Android 系统 TTS API 被加回" ""
check_keyword_ere '(^|[^[:alnum:]_])TextToSpeech[[:space:]]*[(]' "直接构造系统 TextToSpeech 被加回" ""
check_keyword_ere 'android\.speech\.tts\.\*' "通配导入 Android 系统 TTS 包被加回" ""
# 旧备份导出文件只允许出现在恢复侧注释/跳过说明里，Backup 导出侧不得再写出它们。
backup_http_hits=$(scan_hits ere '"httpTTS\.json"|"httpTtsVoices\.json"' '' \
  app/src/main/java/io/legado/app/help/storage/Backup.kt \
  app/src/main/java/io/legado/app/help/storage/BackupConfig.kt)
backup_http_status=$?
if [ "$backup_http_status" -ne 0 ]; then
  printf '错误：旧备份导出扫描失败（退出码 %s）。\n' "$backup_http_status" >&2
  exit "$backup_http_status"
fi
[ -n "$backup_http_hits" ] && {
  report "旧备份 HTTP TTS 导出被加回"
  printf '%s\n' "$backup_http_hits" | sed 's/^/    /'
}

echo "== 3. 数据库 schema 是否含已删除的表 =="
SCHEMA_DIR="app/schemas/io.legado.app.data.AppDatabase"
if [ -d "$SCHEMA_DIR" ]; then
  latest=$(ls "$SCHEMA_DIR"/*.json 2>/dev/null | sort -V | tail -1)
  if [ -n "$latest" ]; then
    if grep -q "ai_chat_conversations\|ai_chat_messages" "$latest" 2>/dev/null; then
      report "最新 schema $(basename "$latest") 含 AI 聊天表"
    fi
  fi
fi

echo
if [ "$FAIL" -eq 0 ]; then
  echo "通过：没有发现被删除功能回流。"
  exit 0
else
  echo "发现需要处理的项（见上）。"
  exit 1
fi

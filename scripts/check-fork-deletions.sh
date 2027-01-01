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
)

for p in "${DELETED_PATHS[@]}"; do
  [ -e "$p" ] && report "重新出现：$p"
done

echo "== 2. 已删除功能的特征关键词是否有新命中 =="
# 关键词 -> 说明。命中即说明钩子被静默合并回来。
# 排除清单里保留的自有功能（听书角色分配用 AiCast*，段评气泡用 Bubble*）。
# 默认排除两类合法引用：数据库迁移里的 DeleteTable 删除语句，以及注释行。
DEFAULT_EXCLUDE='DeleteTable|:[0-9]+:[[:space:]]*(\*|//|/\*)'

check_keyword() {
  local kw="$1" why="$2" extra_exclude="$3"
  local exclude="$DEFAULT_EXCLUDE"
  [ -n "$extra_exclude" ] && exclude="$DEFAULT_EXCLUDE|$extra_exclude"
  local hits
  hits=$(grep -rn --include=*.kt --include=*.xml "$kw" app/src 2>/dev/null \
         | grep -vE "$exclude" | head -5)
  [ -n "$hits" ] && { report "${why}（关键词 ${kw}）"; printf '%s\n' "$hits" | sed 's/^/    /'; }
}

# 使用 ERE 的关键词检查：避免 BSD grep 对 BRE \b 的兼容差异。
check_keyword_ere() {
  local kw="$1" why="$2" extra_exclude="$3"
  local exclude="$DEFAULT_EXCLUDE"
  [ -n "$extra_exclude" ] && exclude="$DEFAULT_EXCLUDE|$extra_exclude"
  local hits
  hits=$(grep -rnE --include=*.kt --include=*.xml "$kw" app/src 2>/dev/null \
         | grep -vE "$exclude" | head -5)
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
# 系统 TTS API 本身不得被直接引入/构造（注释行已由 DEFAULT_EXCLUDE 排除，本脚本不在 app/src 内）。
check_keyword_ere 'android\.speech\.tts\.TextToSpeech' "直接依赖 Android 系统 TTS API 被加回" ""
check_keyword_ere '(^|[^[:alnum:]_])TextToSpeech[[:space:]]*[(]' "直接构造系统 TextToSpeech 被加回" ""
check_keyword_ere 'android\.speech\.tts\.\*' "通配导入 Android 系统 TTS 包被加回" ""
# 旧备份导出文件只允许出现在恢复侧注释/跳过说明里，Backup 导出侧不得再写出它们。
backup_http_hits=$(grep -rnE '"httpTTS\.json"|"httpTtsVoices\.json"' \
  app/src/main/java/io/legado/app/help/storage/Backup.kt \
  app/src/main/java/io/legado/app/help/storage/BackupConfig.kt 2>/dev/null \
  | grep -vE ':[0-9]+:[[:space:]]*(\*|//|/\*)' | head -5)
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

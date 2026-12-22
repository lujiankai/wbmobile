import 'language.dart';

/// Legacy records and local Java services use fixed Chinese status strings.
/// Apply this only to status/error fields. Never process a message, file, user
/// summary, command output or protocol data through these adapters.
String memoryReason(String raw) {
  if (languages.locale.languageCode == 'zh') return raw;
  return raw.split('；').map(_reasonPart).join(' · ');
}

String _reasonPart(String raw) {
  for (final entry in {
    '关键词：': tr.reasonTerms,
    '事实键：': tr.reasonFact,
    '包名：': tr.reasonPackage,
    '版本：': tr.reasonVersion,
  }.entries) {
    if (raw.startsWith(entry.key)) {
      return entry.value(raw.substring(entry.key.length).replaceAll('、', tr.listSeparator));
    }
  }
  final mentions = RegExp(r'^重复偏好（第 (\d+) 次出现）$').firstMatch(raw);
  if (mentions != null) return tr.reasonSeen(mentions[1]!);
  final similarity = RegExp(r'^重复偏好（与上文相似度 (\d+)%）$').firstMatch(raw);
  if (similarity != null) return tr.reasonSimilar(similarity[1]!);
  final steps = RegExp(r'^有成功证据的操作（(\d+) 步工具全部成功 \+ 用户确认）$').firstMatch(raw);
  if (steps != null) return tr.reasonSuccess(steps[1]!);
  return switch (raw) {
    '旧文件正文' => tr.reasonLegacy,
    '相关正文' => tr.reasonBody,
    '标签命中' => tr.reasonTag,
    '近期更新' => tr.reasonRecent,
    '已验证成功' => tr.reasonVerified,
    '版本不明' => tr.reasonVersionUnknown,
    '手动选择' => tr.reasonManuallySelected,
    '本轮再次引用' => tr.reasonReused,
    '明确要求记住（原话触发）' => tr.reasonExplicit,
    '带「以后/下次/一律」等长期偏好措辞' => tr.reasonFuture,
    '疑似纠正（请确认要不要长期记住）' => tr.reasonCorrection,
    '项目决定（当前会话已绑定项目）' => tr.reasonProject,
    '智能记忆工具建议（本轮用户原话，待确认）' => tr.reasonSuggested,
    '涉及敏感操作，每次仍按当次授权执行' => tr.reasonSensitive,
    '已去掉绝对坐标，仅保留语义步骤' => tr.reasonCoordinates,
    '已置顶' => tr.pinned,
    _ => raw,
  };
}

String nativeMessage(String raw) {
  if (raw.isEmpty || languages.locale.languageCode == 'zh') return raw;
  final failure = RegExp(r'^请求失败（HTTP (\d+)），请重新连接后重试$').firstMatch(raw);
  if (failure != null) return tr.failureHttp(failure[1]!);
  final stop = RegExp(r'^停止未确认（HTTP (\d+)）$').firstMatch(raw);
  if (stop != null) return tr.unknownStopHttp(stop[1]!);
  for (final prefix in {
    'node 运行时不存在：': tr.nodeMissing,
    '引擎脚本不存在：': tr.engineMissing,
    '启动失败：': tr.engineStartError,
    '保存失败：': tr.saveFailedDetails,
    '未知操作：': tr.unknownMemoryAction,
  }.entries) {
    if (raw.startsWith(prefix.key)) return prefix.value(raw.substring(prefix.key.length));
  }
  return switch (raw) {
    '缺少账号或会话' => tr.accountOrSessionRequired,
    '这个会话属于其他账号，请新建会话' => tr.chatOwnedByOther,
    '项目不存在或不属于当前账号' => tr.unknownProject,
    '此会话已有项目或引用记录，请新建会话后选择项目' => tr.projectLocked,
    '会话不存在' => tr.missingChat,
    '未识别账号' => tr.unknownAccount,
    '项目名不能为空' => tr.projectRequired,
    '缺少会话' => tr.missingSession,
    '没有这条记忆' => tr.memoryNotFound,
    '未识别账号，不能保存记忆' => tr.noAccountSave,
    '疑似包含凭证/验证码/令牌/卡号等敏感信息，记忆库不保存' => tr.sensitiveMemory,
    '项目范围必须选择当前账号下的项目' => tr.projectForAccount,
    '旧版本读取失败' => tr.revisionUnavailable,
    '记忆不存在' => tr.memoryDeleted,
    '此条记忆已被修改，请重新打开' => tr.memoryModified,
    '回收站里的记忆请先恢复再编辑' => tr.restoreBeforeEditing,
    '该候选已忽略，不再编辑' => tr.ignoredCandidate,
    '这条事实键已被另一条记忆占用' => tr.duplicateFact,
    '已存在同键的有效记忆，不能直接恢复' => tr.restoreConflict,
    '操作经验已变化' => tr.procedureChanged,
    '只有经验记忆可以验证' => tr.onlyProcedure,
    '当前状态不能验证' => tr.cannotVerify,
    '请先登录' => tr.loginFirst,
    '超过 5 条上限' => tr.memoryTooMany,
    '分类预算不足' => tr.memoryBudgetType,
    '端口 8891 被别的进程占用了，不是本应用的引擎。' => tr.enginePortBusy,
    '引擎进程启动失败' => tr.engineProcessFailed,
    '引擎 40 秒内没起来。' => tr.engineTimeout,
    '引擎已启动，但本地认证失败。' => tr.engineAuthFailed,
    '无' => tr.noPrivilege,
    '无线ADB（shell）' => tr.privAdb,
    '找不到这个技能，刷新后再试' => tr.skillUnavailable,
    '插件技能要跟着插件走，请到「市场」里卸载或启用插件' => tr.managePlugin,
    '本条消息的图片空间不足，请分开发送' => tr.imageBudget,
    '图片压缩失败，请按文件添加或分开发送' => tr.imageFailed,
    '无法确认引擎已停止，请检查执行结果' => tr.stopCheck,
    '无法创建会话' => tr.chatCreateError,
    '还没有会话，先建会话再改设置' => tr.chatBeforeSettings,
    '还没有会话，先建会话再切模型' => tr.chatBeforeModel,
    '当前会话已改变，请重新发送' => tr.chatChanged,
    '会话尚未就绪，请重新连接' => tr.reconnectChat,
    '记忆授权已变化，请核对后重新发送' => tr.permissionsChanged,
    '回复连接已中断，请重新连接后重试' => tr.replyLost,
    '消息或图片过大，请压缩后重试' => tr.promptTooLong,
    '长时间未收到回复，请重新连接后重试' => tr.replyTimedOut,
    '停止未确认' => tr.stopUnknown,
    '这条授权请求已结束' => tr.permissionEnded,
    '这条请求已结束' => tr.requestExpired,
    '引擎尚未接收本次回复' => tr.answerNotReceived,
    '恢复的会话与所选会话不一致' => tr.resumeMismatch,
    '引擎返回空响应' => tr.emptyEngineReply,
    '本地网关地址无效' => tr.gatewayAddressInvalid,
    '还没有会话' => tr.chatsEmpty,
    '连接器配置保存失败' => tr.connectorSaveFailed,
    '还没填 App ID / App Secret' => tr.missingAppCredentials,
    '连接器未启用或没填凭证' => tr.connectorNotReady,
    '网关没在监听' => tr.gatewayStopped,
    'App ID 含非法字符或长度不对，正确形状是 cli_ 加约 16 位小写字母数字' => tr.badAppId,
    'App ID 格式不对：应以 cli_ 开头、约 16 位小写字母数字，别把 App Secret 填进来。本次没有保存。' => tr.badIdNotSaved,
    '请使用当前回调端口的本机地址' => tr.localCallbackRequired,
    '连接器操作失败' => tr.connectorActionFailed,
    '拿不到 root：可能没装 su，或者授权框被拒绝了' => tr.rootUnavailableDetails,
    '虚拟屏需要特权通道：root、Shizuku（root 模式）或已连上的无线 ADB，任选其一即可' => tr.displayPrivRequired,
    '虚拟屏启动超时' => tr.displayTimeout,
    '附件保存失败' => tr.attachmentSaveFailed,
    'wb: 没有这个记忆文件' => tr.legacyMissing,
    '文件在读取时已修改，请重新打开' => tr.legacyChanged,
    'wb: 文件超过 64KB，请用文件工具查看' => tr.legacyTooLarge,
    '本机记忆查询未完成' => tr.memoryServiceUnavailable,
    'wb: 内容超过 64KB' => tr.legacyLimit,
    '账号不符' => tr.wrongAccount,
    '缺少 id' => tr.memoryKeyMissing,
    '状态不合法' => tr.invalidState,
    '项目范围不符' => tr.memoryScopeWrong,
    '记忆范围不符' => tr.memoryScopeMismatch,
    '缺少账号、经验或结果' => tr.missingVerifyInput,
    '引用记录已变化' => tr.staleRef,
    '范围不明' => tr.unknownMode,
    '已停用或已删除' => tr.disabledOrRemoved,
    '版本已变' => tr.revisionChanged,
    '缺少会话编号' => tr.noSessionId,
    '缺少消息编号' => tr.noMessageId,
    '缺少授权请求编号' => tr.missingApproval,
    'ACP 连接缺少 connectionId' => tr.noAcpId,
    '引擎未返回请求结果' => tr.missingEngineResult,
    '摘要不能为空' => tr.summaryRequired,
    '保存失败' => tr.saveFailed,
    '上一条消息还在处理中' => tr.previousBusy,
    '已过期' => tr.expired,
    '预算不足' => tr.noBudget,
    '应用自身' => tr.appOnly,
    '本地网关未启动' || '本地服务未启动' => tr.gatewayStopped,
    _ => raw,
  };
}

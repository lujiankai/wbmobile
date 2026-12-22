/// Only inspect engine errors. Never interpret assistant text, tool output,
/// quota failures or a gateway key rejection as an account logout.
bool accountAuthExpired(Object? error) {
  if (error is Map) {
    final data = error['data'];
    if (data is Map) {
      if (data['subcategory'] == 'auth_forbidden') return false;
      if (data['category'] != null && data['category'] != 'auth') return false;
      if (data['subcategory'] == 'auth_expired' ||
          data['code'] == 14015 ||
          (data['category'] == 'auth' && data['statusCode'] == 401)) {
        return true;
      }
    }
    // ACP's authRequired error, including older versions without error.data.
    if (error['code'] == -32000 || error['code'] == 14015) return true;
    error = error['message'];
  }
  if (error == null) return false;
  final text = error.toString();
  return RegExp(
    r'\b(?:authentication required|not authenticated|unauthenticated|not logged in|'
    r'auth_expired|(?:access[ _-]?token|login|authentication|session)[ _-](?:has |is )?expired|'
    r'please (?:log|sign) in again)\b|(?:登录状态|登录|认证|凭证|令牌)(?:已|已经)?(?:失效|过期)|请(?:先|重新)登录',
    caseSensitive: false,
  ).hasMatch(text);
}

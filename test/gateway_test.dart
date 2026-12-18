import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/rest.dart';

void main() {
  late HttpServer local;
  late WbRest rest;
  late List<({String path, String? token, String body})> requests;

  setUp(() async {
    local = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    requests = [];
    rest = WbRest(local.port, appKey: 'app', execKey: 'privileged');
    local.listen((r) async {
      requests.add((
        path: r.uri.toString(),
        token: r.headers.value('x-wb-token'),
        body: await utf8.decoder.bind(r).join(),
      ));
      if (r.uri.path == '/redirect') {
        r.response.statusCode = 302;
        r.response.headers.set('location', '/not-expected');
      } else {
        r.response.write('{"ok":true}');
      }
      await r.response.close();
    });
  });

  tearDown(() => local.close(force: true));

  test('REST、附件、截图和特权请求使用对应的凭证', () async {
    await rest.healthStatus();
    await rest.upload('a.txt', Uint8List.fromList([97]));
    await rest.adbShell('id');
    expect(requests.map((r) => r.token), ['app', 'app', 'privileged']);
    expect(requests[1].body, 'a');
    expect(rest.imageHeaders['x-wb-token'], 'app');
    expect(rest.vscreenShotUrl(), isNot(contains('token')));
  });

  test('连接器凭证和授权码只出现在 JSON 请求体', () async {
    await rest.connectorSave(appSecret: 'test-secret', userToken: 'test-token');
    await rest.connectorOauthManual(
      'http://127.0.0.1:3846/?code=abc&state=nonce',
    );
    expect(requests.first.path, '/_connectors/save');
    expect(jsonDecode(requests.first.body)['appSecret'], 'test-secret');
    expect(requests.last.path, '/_connectors/oauth/manual');
    expect(jsonDecode(requests.last.body), {'code': 'abc', 'state': 'nonce'});
    for (final invalid in [
      'abc',
      'http://127.0.0.1:3846/?code=abc',
      'http://127.0.0.1:3846/?code=x&state=a&state=b',
    ]) {
      await expectLater(
        rest.connectorOauthManual(invalid),
        throwsFormatException,
      );
    }
    expect(requests, hasLength(2));
  });

  test('网关不跟随重定向，也不把凭证发送给其他地址', () async {
    await expectLater(rest.getJson('/redirect'), throwsA(isA<WbRestError>()));
    await expectLater(rest.getJson('@other.example/'), throwsArgumentError);
    expect(requests, hasLength(1));
  });
}

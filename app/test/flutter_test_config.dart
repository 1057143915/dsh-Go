// Runs around every test file under test/: real fonts first (strict: a
// missing font fails the run), so no test measures or draws the test
// engine's box font. No binding here: tests that never pump keep real
// sockets and HTTP.

import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support/test_defaults.dart';
import 'support/test_fonts.dart';

Future<void> testExecutable(FutureOr<void> Function() testMain) async {
  await loadTestFonts();
  // Also sets debugDesktop = false: the phone layout unless a test asks.
  applyTestDefaults();
  // Preferences outlive a single test: without this, a draft one test typed is
  // restored by the next one and changes the geometry it measures.
  setUp(() => SharedPreferences.setMockInitialValues({}));
  await testMain();
}

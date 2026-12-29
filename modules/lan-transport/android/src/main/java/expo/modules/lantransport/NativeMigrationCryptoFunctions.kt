package expo.modules.lantransport

import android.content.Context
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

internal fun ModuleDefinitionBuilder.registerNativeMigrationCrypto(context: () -> Context) {
  AsyncFunction("beginMigrationCrypto") { sessionId: String -> NativeMigrationCrypto.begin(sessionId) }
  AsyncFunction("deriveMigrationCrypto") { sessionId: String, peerPublicKey: String -> NativeMigrationCrypto.derive(sessionId, peerPublicKey) }
  AsyncFunction("sealMigrationCrypto") { sessionId: String, aad: String, plaintext: String -> NativeMigrationCrypto.seal(sessionId, aad, plaintext) }
  AsyncFunction("openMigrationCrypto") { sessionId: String, aad: String, ciphertext: String -> NativeMigrationCrypto.open(sessionId, aad, ciphertext) }
  AsyncFunction("clearMigrationCrypto") { sessionId: String -> NativeMigrationCrypto.clear(sessionId) }
  AsyncFunction("sealMigrationFile") { sessionId: String, aad: String, inputUri: String, outputUri: String ->
    NativeMigrationCrypto.sealFile(sessionId, aad, inputUri, outputUri, context().cacheDir)
  }
  AsyncFunction("openMigrationFile") { sessionId: String, aad: String, inputUri: String, outputUri: String ->
    NativeMigrationCrypto.openFile(sessionId, aad, inputUri, outputUri, context().cacheDir)
  }
}

## 2026-12-02 — MFA (publickey + password/KBI) y compatibilidad DSA en terminal cbssh (cbssh-terminal / TODO 1040)
**Summary**: Auditados y cerrados 8 TODOs obsoletos ya validados previamente (204, 220, 227, 283-286, 299) y resuelto TODO 1040 en el transporte experimental `CbsshTerminalTransport` manteniendo `SSH.kt` (Trilead) intacto y por defecto: (1) En `CbsshTerminalTransport.kt` y `TerminalAuthHandler.kt`, tras firmar una clave en cbssh 0.5.1 (donde `signPublicKey()` descarta `allowedMethods` tras `partialSuccess`), se difiere `onPasswordNeeded()` cuando KBI no estaba en el conjunto inicial y se envía un probe `publickey` sin firma (`MethodRefreshAuthHandler`) para que `SshConnection` actualice `allowedAuthentications` con los métodos reales restantes del servidor y complete el segundo factor (`password` o `keyboard-interactive`) con soporte de reintentos y cancelación; el fallback KBI->password ahora verifica que KBI estuviera en `lastAvailableMethods`; (2) Creado `DsaSshSigner.kt` (codificación `ssh-dss` y firma `SHA1withDSA` de 40 bytes RFC 4253 §6.6 en JCA puro) e integrado en `TerminalAuthHandler.kt` para mantener paridad con claves DSA generadas/importadas sin depender de Trilead.
**Verified**: `./init.sh` BUILD SUCCESSFUL (172 unit tests, 0 fallos; 4 nuevos en `DsaSshSignerTest` + 3 nuevos en `TerminalAuthHandlerTest` verificando MFA y DSA contra oráculo `DSASHA1Verify`), `./gradlew integrationTest` BUILD SUCCESSFUL (25/25 tests Docker OpenSSH: 15 en `SshTerminalDockerIntegrationTest` incluyendo 4 escenarios reales de MFA `publickey,password`, retry de contraseña MFA, `publickey,keyboard-interactive` vía PAM y rechazo sin clave autorizada sin pedir contraseña + 10 en `SftpClient2DockerIntegrationTest`), `./gradlew -PuseCbsshTerminal=true assembleDebug` y `./gradlew assembleDebug` (Trilead default) BUILD SUCCESSFUL, `git diff SSH.kt` vacío. `adb connect 127.0.0.1:15555` reportó dispositivo offline; smoke test Android (TODO 1037) pendiente.
**Completed**: TODO 1040 (cbssh-terminal sigue `in-progress` hasta smoke test Android y aprobación del usuario)
---
## 2026-11-16 16:42 — ClientSSH
**Summary**: Auditados TODOs pendientes (cerrados 890 y 182 ya implementados) y corregido bug-025 (TODO 263): cierre NonCancellable de handles SFTP en TransferEngine/CbsshTransfer/SftpClient2, protección de markDead contra CancellationException, rethrow de CancellationException en downloadViaMediaStore para limpiar notificación, limpieza completa en uploadFileDirect y acotación de cancelTransfer WorkManager a uploads.
**Verified**: ./init.sh BUILD SUCCESSFUL (165 unit tests pasando, 2 nuevos en TransferEngineDownloadTest y TransferEngineUploadTest), ./gradlew integrationTest --tests SftpClient2DockerIntegrationTest (10 tests Docker OpenSSH pasando, incluido cancelación mid-download), y ./gradlew assembleDebug BUILD SUCCESSFUL.
**Completed**: none
---
## 2026-11-16 — Auditoría de pendientes y fix de cancelación segura SFTP (bug-025 / TODO 263)
**Summary**: Auditados los TODOs pendientes (cerrados 890 y 182 por estar ya implementados en 6241bb33/bug-017) e implementado bug-025 (TODO 263): (1) TransferEngine.kt, CbsshTransfer.kt y SftpClient2.copyDataSingleFile ahora cierran handles remotos bajo withContext(NonCancellable) + withTimeoutOrNull(5s) evitando fugas de handles cuando la corrutina se cancela; (2) TransferEngine re-lanza CancellationException antes de manejar SftpResult.IoError y SftpClient2.markDead() nunca marca desconectada la sesión compartida por CancellationException; (3) SftpViewModel.downloadViaMediaStore re-lanza CancellationException tras limpiar el URI pendiente para que startDownload cancele la notificación; (4) uploadFileDirect cancela notifId y limpia transferJobs bajo NonCancellable; (5) cancelTransfer() solo cancela WorkManager cuando !activeTransfer.isDownload.
**Verified**: ./init.sh BUILD SUCCESSFUL (165 tests unitarios, 0 fallos; 2 nuevos tests de cancelación NonCancellable en TransferEngineDownloadTest y TransferEngineUploadTest); ./gradlew integrationTest --tests SftpClient2DockerIntegrationTest (10 tests Docker OpenSSH, incluido test real de cancelación mid-download manteniendo sesión compartida viva); ./gradlew assembleDebug BUILD SUCCESSFUL.
**Completed**: bug-025
---
## 2026-11-16 15:12 — ClientSSH
**Summary**: Diagnosticadas en dispositivo real y corregidas las desconexiones repentinas (bug-024): WakeLock/WifiLock en TerminalService, fix de races e IPs vacías en ConnectivityMonitor y TerminalBridge, keepalive 20s y DisconnectReason preciso en Relay/SSH/CbsshTerminalTransport, banner de grace period en ConsoleScreen, reconexión SFTP en SftpViewModel e instalación en Xiaomi 25069PTEBG.
**Verified**: ./init.sh BUILD SUCCESSFUL (163 tests unitarios pasando), assembleDebug -PuseCbsshTerminal=true instalado vía adb install -r en 192.168.50.4:5555, y assembleRelease con R8 BUILD SUCCESSFUL.
**Completed**: none
---
## 2026-11-16 — Fix desconexiones repentinas: WakeLock/WifiLock, ConnectivityMonitor y Grace Period UI (bug-024)
**Summary**: Diagnosticadas en dispositivo real (cache/logs + dumpsys power en Xiaomi 25069PTEBG) y corregidas las causas de desconexiones repentinas: (1) TerminalService adquiere PARTIAL_WAKE_LOCK y WifiLock mientras existan TerminalBridges activos evitando suspensión de keepalives en HyperOS/Doze; (2) ConnectivityMonitor inicializa defaultNetwork con activeNetwork, espera LinkProperties con IPs reales antes de emitir onConnectivityRestored y notifica cambios de red por defecto; (3) TerminalBridge resuelve la race onAvailable->onLost con misma IP, ignora snapshots con IP vacía en onNetworkRestored y clasifica cortes en grace period como NETWORK_LOST; (4) Relay reporta REMOTE_EOF/IO_ERROR/NETWORK_LOST, SSH/CbsshTerminalTransport bajan keepalive a 20s y respetan grace period; (5) ConsoleScreen muestra banner de networkStatusMessage y SftpViewModel reconecta automáticamente antes de mkdir/delete/rename.
**Verified**: ./init.sh BUILD SUCCESSFUL (163 unit tests pasando, 5 nuevos en ConnectivityMonitorTest y TerminalBridgeNetworkTest); assembleDebug (-PuseCbsshTerminal=true) compilado e instalado en Xiaomi 25069PTEBG (192.168.50.4:5555); assembleRelease con R8 BUILD SUCCESSFUL.
**Completed**: bug-024
---
## 2026-10-29 03:41 — ClientSSH
**Summary**: Corregido el fallo de borrado de carpetas SFTP y borrado múltiple (bug-023): resuelto deadlock de Semaphore en deleteDirectoryRecursive, detección robusta de carpetas con longname, feedback visual isLoading=true en SftpViewModel e implementación de deleteSelected() en SftpScreen.
**Verified**: 2 tests Docker en SftpClient2DockerIntegrationTest (rmdir vacío y borrado recursivo con archivos y subdirectorios), ./init.sh BUILD SUCCESSFUL (158 tests unitarios pasando) y assembleDebug (-PuseCbsshTerminal=true) BUILD SUCCESSFUL.
**Completed**: none
---
## 2026-10-29 — Corrección de borrado de carpetas SFTP y borrado múltiple (bug-023)
**Summary**: Corregido el fallo y cuelgue al borrar carpetas en SFTP con cbssh: (1) En SftpClient2.deleteDirectoryRecursive se eliminó el deadlock del Semaphore(8) moviendo semaphore.withPermit exclusivamente a las operaciones I/O hoja (client.remove y client.rmdir), permitiendo que la navegación recursiva fluya sin retener permisos en niveles padres; (2) Añadida detección robusta de directorios combinando permisos POSIX con fallback a entry.longname.startsWith("d"); (3) En SftpViewModel.deleteEntry se activó feedback visual con isLoading=true y logs de DebugLogger, refrescando la lista al terminar y mostrando mensajes de error claros; (4) Implementada la función deleteSelected() en SftpViewModel y conectada con diálogo de confirmación en SftpScreen.kt, resolviendo el botón muerto en el menú superior.
**Verified**: 2 nuevos tests de integración en SftpClient2DockerIntegrationTest (creación y borrado de directorio vacío y directorio anidado con archivos sobre OpenSSH Testcontainers); ./init.sh BUILD SUCCESSFUL (158 tests pasando); assembleDebug (-PuseCbsshTerminal=true) BUILD SUCCESSFUL.
**Completed**: bug-023
---
## 2026-10-28 21:28 — ClientSSH
**Summary**: Implementada detección reactiva de pérdida de red y resiliencia de conexión (feat-022): ConnectivityMonitor en TerminalService con NetworkCallback, Grace Period de 30s en TerminalBridge tolerante a roaming, recolección activa de client.disconnectedFlow en CbsshTerminalTransport, y proactividad en keepalive de SSH.kt (trilead).
**Verified**: ./init.sh BUILD SUCCESSFUL (158 tests unitarios pasando, 0 fallos), compileDebug, assembleDebug (-PuseCbsshTerminal=true y default trilead) y assembleRelease con R8 pasando limpios.
**Completed**: none
---
## 2026-10-28 — Resiliencia de red y detección de desconexión (feat-022)
**Summary**: Implementada detección reactiva de pérdida de red y resiliencia de conexión inspirada en ConnectBot (cbssh): (1) ConnectivityMonitor creado con ConnectivityManager.NetworkCallback y registrado en TerminalService; (2) Grace Period de 30s en TerminalBridge: al perder la red muestra aviso informativo sin matar la sesión, reanudando transparentemente si la red vuelve con la misma IP, o despachando DisconnectReason.NETWORK_LOST si la IP cambia o el timer expira; (3) Colección activa de client.disconnectedFlow en CbsshTerminalTransport propagando caídas del motor cbssh inmediatamente a TerminalBridge; (4) Proactividad en keepalive de SSH.kt (trilead) despachando IO_ERROR tras 2 fallos consecutivos (60s) en vez de ignorar la excepción.
**Verified**: 10 nuevos tests unitarios (TerminalBridgeNetworkTest y ConnectivityMonitorTest); ./init.sh BUILD SUCCESSFUL (158 tests unitarios pasando, 0 fallos); assembleDebug (default trilead y -PuseCbsshTerminal=true opt-in cbssh) y assembleRelease con R8 pasando limpios.
**Completed**: feat-022
---
## 2026-10-28 20:09 — ClientSSH
**Summary**: Resuelto fallo preexistente de R8 en assembleRelease (bug-021). Se agregaron reglas -dontwarn para net.i2p.crypto.eddsa.** y org.bouncycastle.** referenciadas opcionalmente por Apache SSHD en proguard-rules.pro.
**Verified**: ./gradlew assembleRelease BUILD SUCCESSFUL (produce app-release-unsigned.apk de 24MB), ./init.sh BUILD SUCCESSFUL (148 tests).
**Completed**: none
---
## 2026-10-28 — Corrección build Release R8 (bug-021)
**Summary**: Resuelto el fallo preexistente de R8 en la build release (`minifyReleaseWithR8`). Se agregaron reglas `-dontwarn` en `app/proguard-rules.pro` para `net.i2p.crypto.eddsa.**`, `org.bouncycastle.crypto.prng.**` y `org.bouncycastle.pqc.crypto.ntruprime.**`, que corresponden a dependencias criptográficas opcionales de Apache Mina SSHD no requeridas en Android.
**Verified**: `./gradlew assembleRelease` pasa en 45s produciendo `app-release-unsigned.apk` de 24MB con minificación y stripping de logs R8; `./init.sh` BUILD SUCCESSFUL con 148 tests unitarios.
**Completed**: bug-021
---
## 2026-10-28 — Correcciones UX y logs en dispositivo (bug-020)
**Summary**: Corregidos 4 issues de UX y logging descubiertos en pruebas en dispositivo real (Xiaomi 25069PTEBG): (1) En HostEditorScreen.kt, portText se almacena ahora como String en vez de Int; se valida 1..65535 sólo dígitos y permite borrar completamente el campo sin reset prematuro a 22 ni salto de cursor al inicio (evita que escribir '2299' resulte en '229922'). (2) En SshFingerprint.kt, se cambió Base64.URL_SAFE por Base64.NO_WRAP or Base64.NO_PADDING para coincidir de forma idéntica con el formato OpenSSH de ssh-keygen -lf (43 caracteres base64 estándar con '+' y '/', sin '=' final). (3) En DarkSshHostKeyVerifier.kt, el tag de logging ahora es configurable (CbsshTerminalTransport pasa 'TerminalHostKey', SftpClient2 pasa 'SftpHostKey'). (4) En TerminalBridge.kt, dispatchDisconnect ahora es idempotente con guard `if (_isClosed || _isDisconnected.value) return`, eliminando notificaciones y logs repetidos al fallar la conexión. (5) En TerminalBridge.kt, onTerminalSizeChanged incluye ahora [nickname|tabId].
**Verified**: SshFingerprintTest verifica algoritmo, 43 chars sin padding y preservación de '+' y '/'; TerminalBridgeDisconnectTest verifica idempotencia de dispatchDisconnect; DarkSshHostKeyVerifierTest 5/5 pasa; ./init.sh BUILD SUCCESSFUL (todos los tests unitarios pasando); assembleDebug y -PuseCbsshTerminal=true assembleDebug exitosos.
**Completed**: bug-020
---
## 2026-10-15 06:47 — ClientSSH
**Summary**: Migración terminal cbssh experimental implementada junto a trilead. Tras corrección del usuario, SSH.kt quedó idéntico a HEAD y sigue por defecto; CbsshTerminalTransport sólo se activa en debug con -PuseCbsshTerminal=true. TerminalTransportFactory no hace fallback entre backends; OsDetector soporta ambas conexiones. Tests para auth/IO/timeouts y 11 casos OpenSSH reales. Pendiente paridad MFA/DSA y Android; NO quitar trilead ni cambiar default sin aceptación. Cambios sin commit.
**Verified**: ./init.sh: 146 tests, 0 fallos; integrationTest:18/18 (11 cbssh terminal+7 SFTP); selector y assembleDebug probados con opt-in y con default; BuildConfig USE_CBSSH_TERMINAL true/false confirmado, APK final default false/trilead. git diff SSH.kt vacío, git diff --check limpio, feature_list.json válido. Sin dispositivo adb; release no revalidada.
**Completed**: none
---
## 2026-10-15 — Terminal cbssh opt-in, trilead estable conservado
**Summary**: En contrib/cbssh-sftp se añadió CbsshTerminalTransport con PTY xterm-256color, shell, resize, script, keepalive, compresión y AuthHandler/SshSigning. Por corrección explícita del usuario NO sustituye todavía al estable: SSH.kt/trilead se restauró idéntico a HEAD y es el default. TerminalTransportFactory elige el backend antes de conectar, sin fallback automático entre clientes ante errores. USE_CBSSH_TERMINAL=false en builds normales y release; sólo debug permite opt-in con `./gradlew -PuseCbsshTerminal=true assembleDebug`. OsDetector conserva la ruta trilead y añade la ruta cbssh.
**Compatibility**: Se detectó que la estrategia cbssh selecciona sólo KBI si el servidor anuncia KBI+password; SSH conserva un fallback explícito a authenticatePassword para evitar repetir KBI hasta MaxAuthTries. En tests Robolectric, ConscryptMode.OFF evita mezclar la detección ChaCha20ParameterSpec de SunJCE con cifrado Conscrypt; no se cambian cifrados en producción.
**Verified**: ./init.sh (146 tests, 0 fallos), ./gradlew integrationTest (18 tests, 0 fallos: 11 de terminal cbssh real OpenSSH y 7 SFTP), selector y assembleDebug con opt-in y default; BuildConfig generado true/false confirmado. APK final generado con default trilead; git diff --check limpio. Docker verifica shell, resize con stty, RSA/SHA2, clave asignada, TOFU y clave cambiada sin pedir contraseña, script, SO, EOF conservando salida, close durante read y durante conexión sin banner.
**Pending**: NO cambiar el default ni retirar trilead hasta paridad y aceptación. La revisión detectó gaps cbssh0.5.1 en MFA publickey+password/KBI (pierde métodos tras partial success) y DSA (SshSigning no lo soporta aunque la app lo permita). Sin dispositivo adb: validar Ed25519/Conscrypt, KBI/OTP, Stay Connected, reconnect, Ctrl+dígitos y transferencias >1 GiB. El timeout interno de KEX cbssh sigue aplicando aunque el watchdog local excluya diálogos. No se revalidó release (R8 EdDSA previo). Cambios sin commit; versiones y progreso previos conservados.
---
## 2026-10-11 05:54 — ClientSSH
**Summary**: Paso 1 migración: commit 6241bb33 de cambios pendientes; Kotlin 2.4.20/KSP 2.3.12/Hilt 2.60.1; cbssh 0.5.1-SNAPSHOT upstream (sshlib+protocol) publicado a mavenLocal y usado por DarkSSH.
**Verified**: compileDebugKotlin OK, ./init.sh BUILD SUCCESSFUL, assembleDebug OK; verificado que upstream contiene d23e6e6 (gate KEX). Sin prueba en dispositivo.
**Completed**: none
---
## 2026-09-26 00:31 — ClientSSH
**Summary**: Seguridad: (1) HostKeyPolicy compartido: rechazo de claves no fijadas incluso de otro algoritmo (cierra downgrade MITM que recibía la contraseña guardada), preferencia de algoritmos conocidos en trilead (setServerHostKeyAlgorithms) y cbssh (hostKeyAlgorithms), mensaje claro de clave cambiada, botón 'Forget host key' con confirmación en Edit Host. (2) Backups: allowBackup=false y data_extraction_rules excluyendo DB/prefs/files en cloud y device-transfer.
**Verified**: HostKeyPolicyTest 3/3; DarkSshHostKeyVerifierTest 5/5 (incluye caso downgrade RSA); ./init.sh BUILD SUCCESSFUL; assembleDebug OK; git diff --check limpio. Pendiente smoke test en dispositivo; build release sigue rota por EdDSA (preexistente).
**Completed**: none
---
## 2026-09-26 00:25 — ClientSSH
**Summary**: Política de logs: eliminado el log de SSH.write que registraba el primer byte de cada tecla (reconstruía contraseñas tecleadas). FileLoggingTree ahora persiste DEBUG+ sólo en builds debug (VERBOSE queda en logcat) y WARN+ en release. ProGuard elimina android.util.Log v/d/i en release. Test FileLoggingPolicyTest. Detectado que la build release ya fallaba en R8 por EdDSA (preexistente, TODO).
**Verified**: FileLoggingPolicyTest 2/2; ./init.sh BUILD SUCCESSFUL; git diff --check limpio; minifyReleaseWithR8 falla igual con y sin el cambio (preexistente).
**Completed**: none
---
## 2026-09-26 00:16 — ClientSSH
**Summary**: Fix: con Stay Connected el cliente SSH seguía pidiendo la clave. Causa: keyboard-interactive (usado por OpenSSH/PAM) nunca usaba ni guardaba la clave recordada. Ahora el prompt de contraseña oculto de keyboard-interactive usa la clave guardada una vez por conexión, guarda la tecleada tras autenticar (persistente sólo con Stay Connected) y la borra si es rechazada; excluye prompts de cambio de contraseña. CredentialStore sólo persiste/lee del almacén cifrado con Stay Connected, y SFTP respeta el flag.
**Verified**: KeyboardInteractivePasswordTest 3/3; ./init.sh BUILD SUCCESSFUL; git diff --check limpio. Pendiente prueba en dispositivo.
**Completed**: none
---
## 2026-09-21 17:01 — ClientSSH
**Summary**: Implementado Ctrl+0 a Ctrl+9 distinguibles para la consola SSH. TerminalView intercepta sólo Ctrl puro sobre fila numérica o keypad antes del fallback ASCII y envía CSI-u ESC[48;5u a ESC[57;5u. Así Ctrl+2 y Ctrl+3 ya no colapsan a NUL/Escape. Añadidas pruebas para los diez dígitos, keypad y modificadores incompatibles.
**Verified**: Baseline ./init.sh BUILD SUCCESSFUL; ./gradlew testDebugUnitTest --tests com.darkssh.client.terminal.emulator.KeyHandlerControlDigitTest BUILD SUCCESSFUL; ./init.sh final BUILD SUCCESSFUL; git diff --check limpio; feature_list.json válido. Pendiente smoke test en dispositivo con la TUI remota.
**Completed**: none
---
## 2026-09-21 — Ctrl+0 a Ctrl+9 distinguibles
**Summary**: Implementado el envío explícito de Ctrl+0 hasta Ctrl+9 mediante CSI-u antes de la conversión ASCII heredada del terminal. La fila numérica y keypad ahora producen ESC[48;5u hasta ESC[57;5u, conservando Ctrl como modificador en lugar de colapsar a caracteres ASCII, NUL o Escape. Ctrl con Shift/Alt y teclas no numéricas mantienen su comportamiento heredado.
**Verified**: KeyHandlerControlDigitTest verifica los diez dígitos de fila, tres teclas keypad y casos que deben permanecer sin manejar; test específico BUILD SUCCESSFUL; ./init.sh final BUILD SUCCESSFUL; git diff --check y feature_list.json válidos.
**Completed**: feat-terminal-ctrl-digits; pendiente smoke test con la TUI remota.
---
## 2026-09-21 16:50 — ClientSSH
**Summary**: Investigado Ctrl+1/Ctrl+2/Ctrl+3 en la consola SSH sin modificar código. MainActivity no los consume y el bridge/SSH entrega bytes intactos; el límite es la semántica ASCII heredada del TerminalView de Termux: Ctrl+1 se colapsa a '1', Ctrl+2 es NUL y Ctrl+3 es ESC. Para atajos distinguibles de TUIs modernas hay que acordar e implementar un protocolo extendido opt-in por host.
**Verified**: ./init.sh BUILD SUCCESSFUL antes de investigar. Lectura y traza verificadas en MainActivity.kt, TerminalView.java, KeyHandler.java, TerminalSession.java, TerminalBridge.kt y SSH.kt; no se modificaron archivos de código.
**Completed**: none
---
## 2026-09-04 03:00 — ClientSSH
**Summary**: Implementada feat-sftp-open-with: tocar un archivo remoto ahora lo descarga a una ruta UUID temporal por host y, al completar, abre el chooser Android mediante FileProvider + ACTION_VIEW. Download contextual conserva guardado permanente. Añadidos MIME para Markdown/texto, nombres seguros, eventos lifecycle/tab-aware, limpieza robusta al cancelar, poda de caché a 24h, compatibilidad API 24/25 y seis pruebas unitarias.
**Verified**: Baseline ./init.sh exitoso; test específico SftpOpenFileUtilsTest exitoso; ./gradlew testDebugUnitTest exitoso; ./init.sh final BUILD SUCCESSFUL; git diff --check limpio; feature_list.json válido. lintDebug ejecutado y falla por 42 errores preexistentes, sin hallazgos nuevos atribuibles a esta feature.
**Completed**: none
---
---
## 2026-09-04 02:57 — ClientSSH
**Summary**: Revisión read-only de los cuatro bloqueantes SFTP Open with tras cambios recientes; API24 resuelto, cancelación y lifecycle parciales, caché aún sin limpieza eventual garantizada.
**Verified**: SftpOpenFileUtilsTest PASS; git diff --check PASS; lintDebug ejecutado y confirmó que ya no hay NewApi en createDownloadNotificationChannel, aunque falla por 42 errores preexistentes.
**Completed**: none
---
---
## 2026-09-04 02:51 — ClientSSH
**Summary**: Revisión read-only de SFTP Open with: detectados problemas API 24-25, lifecycle/eventos y limpieza de caché/cancelación; sin modificar fuentes.
**Verified**: Ejecutado :app:testDebugUnitTest --tests com.darkssh.client.util.SftpOpenFileUtilsTest (PASS) y git diff --check sobre archivos revisados (PASS).
**Completed**: none
---
---
## 2026-09-03 — SFTP Open with
**Summary**: Implementada apertura de archivos remotos al estilo file manager. Un toque sobre un archivo lo descarga temporalmente a una ruta UUID única dentro de cacheDir/sftp-open/<hostId>, conserva nombre/extensión, muestra progreso y luego emite un evento one-shot. La UI usa un SftpViewModel separado por host y solo consume el evento con la pestaña activa y lifecycle RESUMED; después crea un content URI con FileProvider y lanza ACTION_VIEW dentro de Intent.createChooser("Open with"). Markdown usa text/markdown; texto/código y formatos estándar reciben MIME por extensión. La acción contextual Download sigue guardando permanentemente en Downloads. Archivos parciales se eliminan incluso bajo cancelación, el cancel tardío no puede abrir el archivo y la caché exitosa mayor a 24h se poda.
**Verified**: 6 tests de SftpOpenFileUtils; testDebugUnitTest BUILD SUCCESSFUL; ./init.sh BUILD SUCCESSFUL; git diff --check y feature_list.json válidos. lintDebug ejecutado tras corregir API 24/25: sigue bloqueado por 42 errores preexistentes, sin hallazgos nuevos atribuibles a esta feature.
**Completed**: feat-sftp-open-with; pendiente smoke test en dispositivo con una app Markdown instalada.
---
## 2026-09-03 04:04 — ClientSSH
**Summary**: Usuario confirmó en dispositivo que el fix real de ConsoleKeyBar funcionó: el viewport del terminal ahora reserva los 44dp de la barra propia cuando el teclado del sistema está cerrado, por lo que la última fila/prompt ya no queda oculta. TODO de validación visual completado.
**Verified**: Confirmación directa del usuario en dispositivo; validación automatizada previa: compileDebugKotlin, testDebugUnitTest e init.sh exitosos.
**Completed**: none
---
---
## 2026-09-03 03:36 — ClientSSH
**Summary**: Revisada la captura real en /pictures. El 'mini teclado' era ConsoleKeyBar (barra propia de 44dp con flechas, Tab e icono de teclado), no Gboard. La barra estaba superpuesta con Alignment.BottomCenter mientras TerminalView ocupaba fillMaxSize, por eso la última fila/prompt quedaba debajo. Revertido el cambio anterior de imeAnimationTarget porque no correspondía. Fix real: constante compartida consoleKeyBarHeight=44.dp y padding inferior de esa altura en el viewport Terminal cuando !imeVisible, permitiendo que TerminalView recalcule sus filas por encima de la barra.
**Verified**: git diff --check limpio; ./gradlew compileDebugKotlin testDebugUnitTest BUILD SUCCESSFUL; ./init.sh BUILD SUCCESSFUL. Pendiente validación visual en dispositivo.
**Completed**: none
---
---
## 2026-09-03 03:27 — ClientSSH
**Summary**: Corregido el padding de la consola SSH cuando Gboard se minimiza y deja una barra/mini teclado. ConsoleScreen mezclaba WindowInsets.ime para detectar visibilidad con WindowInsets.imeAnimationTarget para el layout; el target no representa necesariamente la altura visible del teclado compacto y causaba solapamiento o padding residual. Se reemplazaron ambos usos de imeAnimationTarget por WindowInsets.ime y se eliminó el import. Cambio limitado a ConsoleScreen.kt, sin tocar los cambios pendientes previos.
**Verified**: ./gradlew compileDebugKotlin testDebugUnitTest BUILD SUCCESSFUL; ./init.sh BUILD SUCCESSFUL. Pendiente validación visual en dispositivo con Gboard minimizado.
**Completed**: none
---
---
## 2026-08-31 04:45 — ClientSSH
**Summary**: Validación final exitosa en dispositivo: el upload real de EnemyAITutorial.zip, 1.475.138.004 bytes, cruzó el rekey del servidor en 1 GiB y terminó al 100%. Log: [UL] Complete: 1475138004B in 82439ms = 17474KB/s, retries=0, finalDepth=26; seguido de Upload OK (SFTP). Esto confirma definitivamente que el fallo era el jar 0.3.3-SNAPSHOT antiguo de cbssh sin OutboundPacketController; el jar reconstruido compatible (Kotlin 2.3.21, 0.3.3-SNAPSHOT) incluye el gate y resuelve el problema. No era sshj, WiFi ni VPN. quality-018 queda validado.
**Verified**: Log del dispositivo confirma 100%, retries=0 y Upload OK después de cruzar 1 GiB; cbssh publishToMavenLocal y DarkSSH --refresh-dependencies compileDebugKotlin/testDebugUnitTest/init.sh también pasaron
**Completed**: none
---
---
## 2026-08-31 04:34 — ClientSSH
**Summary**: Causa final identificada: DarkSSH ejecutaba un jar Maven Local 0.3.3-SNAPSHOT antiguo sin SshConnection.OutboundPacketController, mientras yo inspeccionaba/testeaba el source actual que sí tiene el gate RFC 4253 para pausar CHANNEL_DATA durante KEX. Eso explica por qué sshj funcionaba y todos los repros del source actual (incluyendo OpenSSH 10.5p1 + 80ms netem) pasaban, pero la app real seguía muriendo exactamente en rekey. Se creó cbssh branch build/0.3.3-kotlin-2.3-rekey-fix, manteniendo Kotlin 2.3.21 y versión 0.3.3 para compatibilidad Hilt, se publicó a Maven Local y el jar nuevo fue verificado con OutboundPacketController. DarkSSH recompiló contra el artefacto nuevo con --refresh-dependencies. quality-018 registrada, pendiente prueba final del upload de 1.4GB.
**Verified**: cbssh :sshlib:compileKotlin + test específico + publishToMavenLocal BUILD SUCCESSFUL; jar contiene SshConnection$OutboundPacketController.class; DarkSSH --refresh-dependencies compileDebugKotlin + testDebugUnitTest + ./init.sh BUILD SUCCESSFUL
**Completed**: none
---
---
## 2026-08-31 — ClientSSH
**Summary**: Causa final encontrada: DarkSSH no estaba ejecutando el source actual de cbssh que yo inspeccionaba, sino un jar 0.3.3-SNAPSHOT antiguo de Maven Local sin OutboundPacketController. Ese gate (commit cbssh d23e6e6) bloquea SSH_MSG_CHANNEL_DATA durante el intercambio de claves; sin él, el SFTP pipelineado sigue enviando datos durante KEX y OpenSSH corta la conexión exactamente en el umbral de rekey. Esto explica por qué sshj no fallaba y por qué todos los repros contra el source actual (incluyendo OpenSSH 10.5p1 + 80ms netem) pasaban. Se creó build/0.3.3-kotlin-2.3-rekey-fix desde el source actual, manteniendo 0.3.3-SNAPSHOT y Kotlin 2.3.21 para no romper Hilt, y se publicó a Maven Local. El jar nuevo sí contiene SshConnection$OutboundPacketController.class; DarkSSH fue recompilado con --refresh-dependencies.
**Verified**: cbssh publishToMavenLocal BUILD SUCCESSFUL; presencia de OutboundPacketController verificada dentro del jar; DarkSSH compileDebugKotlin + testDebugUnitTest + ./init.sh BUILD SUCCESSFUL
**Completed**: quality-018 queda in-progress hasta validar el upload de 1.4 GB en dispositivo

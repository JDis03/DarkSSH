## 2026-12-24 02:35 — ClientSSH
**Summary**: bug-031 cerrado: el usuario confirmó en su Xiaomi que el símbolo '%' ya no sale al reconectar. feature_list actualizado y commits subidos a contrib/cbssh-sftp.
**Verified**: APK instalado con md5 idéntico al compilado; confirmación manual del usuario ('si funciono'), sin detallar si probó también el caso de TUI abierta. Tests previos: 220/220 unitarios.
**Completed**: none
---
## 2026-12-24 02:31 — ClientSSH
**Summary**: bug-031: el '%' al reconectar salía porque la shell nueva heredaba el cursor detrás del prompt viejo. Añadido prepareForNewShell antes de arrancar el Relay en reconexiones; también limpia pantalla alternativa, ratón y secuencias a medias. Commit local, sin push ni instalar en el teléfono.
**Verified**: TerminalBridgeReconnectScreenTest con bytes reales de zsh: 3/4 fallaban antes, 4/4 pasan después; testDebugUnitTest 220/220; ./init.sh y assembleDebug -PuseCbsshTerminal=true ejecutados. No probado en dispositivo.
**Completed**: none
---
## 2026-12-24 02:24 — ClientSSH
**Summary**: Revisados PR #3 (cbssh por defecto en todos los builds, 5313c61a) y PR #4 (instalar APK desde SFTP, 17f392a7) contra contrib/cbssh-sftp. Sin bloqueantes de código en ninguno; ambos siguen en borrador, sin fusionar ni comentar en GitHub. Falta prueba en dispositivo: APK release con cbssh (#3) y flujo del instalador en Xiaomi (#4). bug-029 fusionado en PR #2 pero sigue in-progress en feature_list.json.
**Verified**: En worktrees: #4 testDebugUnitTest 223/223 y assembleRelease OK, REQUEST_INSTALL_PACKAGES en el manifest release; #3 testDebugUnitTest 216/216, assembleRelease OK con USE_CBSSH_TERMINAL=true y CbsshTerminalTransport presente en mapping.txt, Docker SFTP 11/11 y terminal 15/15, assembleDebug -PuseCbsshTerminal=false OK con flag false; #3+#4 combinados 223/223 y assembleRelease OK. Nada probado en dispositivo.
**Completed**: none
---
## 2026-12-15 08:30 — ClientSSH
**Summary**: Final review and full verification of PR #2 at commit a9d4c45f (ViewportSize moved out of companion object). All unit tests (216/216), debug builds (Trilead + cbssh), and Docker OpenSSH integration tests (26/26) passed cleanly. Posted Verified & LGTM comment on GitHub PR #2 and returned local workspace to contrib/cbssh-sftp.
**Verified**: On PR #2 (a9d4c45f): ./init.sh (216/216 unit tests passed, 0 failures/errors/skipped), ./gradlew assembleDebug (Trilead OK), ./gradlew -PuseCbsshTerminal=true assembleDebug (cbssh OK), ./gradlew integrationTest (26/26 Docker OpenSSH tests passed: SftpClient2DockerIntegrationTest 11/11 + SshTerminalDockerIntegrationTest 15/15). Posted LGTM at https://github.com/JDis03/DarkSSH/pull/2#issuecomment-7733358385. Returned cleanly to contrib/cbssh-sftp.
**Completed**: none
---
## 2026-12-15 07:41 — ClientSSH
**Summary**: Revisado estado del proyecto, verificado ./init.sh (208/208 tests), commiteado WIP de bug-029 (b030aff5) y sincronizados progress.md/progress-archive.md para subir contrib/cbssh-sftp a origin y facilitar revisión externa. Detectado posible deadlock/timeout de 2s en bug-029: ConsoleScreen solo monta TerminalView cuando sessionState == Connected (después de awaitTerminalSize).
**Verified**: ./init.sh BUILD SUCCESSFUL (208 unit tests, 0 fallos, 0 errores); git commit b030aff5; pendiente push a origin/contrib/cbssh-sftp en el paso siguiente.
**Completed**: none
---
## 2026-12-14 18:41 — ClientSSH
**Summary**: Instalado en el Xiaomi el APK debug con terminal cbssh (-PuseCbsshTerminal=true) sobre 942c1ac9 para que el usuario pruebe manualmente la terminal cbssh con el código del PR #1. Release sigue con Trilead por defecto.
**Verified**: ./gradlew assembleDebug -PuseCbsshTerminal=true OK; BuildConfig debug USE_CBSSH_TERMINAL = true; adb install -r Success; md5 del APK instalado comparado con el compilado.
**Completed**: none
---
## 2026-12-14 18:35 — ClientSSH
**Summary**: Probado en Xiaomi 25069PTEBG el PR #1 fusionado (APK debug Trilead): reconexión automática tras RST sin prompt, cierre de pestaña con conexión muerta sin bloquear la UI, SFTP mover archivo/carpeta (incluido cruce de sistema de archivos), mover a carpeta de solo lectura conserva el origen, descarga con sha256 idéntico y upload rechazado sin matar la sesión. Encontrados 4 fallos previos ajenos al PR (keepalive Trilead ciego, fechas SFTP año 58923, symlinks a carpetas, mensaje SCP) registrados como TODO.
**Verified**: En dispositivo vía adb (túnel 127.0.0.1:15555), APK md5 verificado igual al compilado de 5052f54e: logs de la app (cache/logs/darkssh_20261214_180541.log), iptables DROP/REJECT tcp-reset por puerto en el servidor, /proc/net/tcp6 del teléfono (FIN_WAIT1 tras cerrar pestaña), sha256sum en servidor y teléfono para move/download/upload, dumpsys dropbox sin ANR/crash, mismo PID 6068 todo el período. ./init.sh BUILD SUCCESSFUL al final. No probado: lecturas cortas SFTP, NEEDS_USER, stall de escritura >512 KB.
**Completed**: none
---
## 2026-12-14 00:27 — ClientSSH
**Summary**: Re-revisado PR #1 tras el fix e7e0c9f5 (cierre de transportes fuera del hilo principal y verificación de directorio en moveFile), publicada aprobación en GitHub, marcado ready y fusionado con rebase en contrib/cbssh-sftp (HEAD 2e7f8af6). Pendiente decisión de UX del prompt en auto-reconnect y prueba en dispositivo.
**Verified**: Sobre e7e0c9f5 en worktree: ./gradlew testDebugUnitTest 208 tests 0 fallos; ./gradlew integrationTest SftpClient2DockerIntegrationTest+SshTerminalDockerIntegrationTest 25/25 contra OpenSSH Docker; ./gradlew assembleRelease (R8) BUILD SUCCESSFUL. gh pr merge con --match-head-commit e7e0c9f5; git diff e7e0c9f5 2e7f8af6 vacío (árbol idéntico). Sin prueba en dispositivo.
**Completed**: none
---
## 2026-12-13 22:47 — ClientSSH
**Summary**: Revisión del PR #1 de JDis03/DarkSSH (claude/project-thread-3uxg10 -> contrib/cbssh-sftp, 5 commits): SFTP move/short reads/quoting/upload refusals y rediseño de reconexión con DisconnectReason tipado y eventos en el hilo principal. Encontrado riesgo de ANR: SSH.close() de Trilead ahora se ejecuta en Main y puede bloquear en channelSendLock. Resto aprobable con observaciones.
**Verified**: En worktree .codenomad/worktrees/pr1-review (b7fcc7d7): ./gradlew testDebugUnitTest EXIT=0, 208 tests 0 fallos; ./gradlew integrationTest SftpClient2DockerIntegrationTest (10/10) y SshTerminalDockerIntegrationTest (15/15) contra OpenSSH en Docker. Bytecode de sshlib-2.2.47 inspeccionado con javap (closeChannel/sendData monitorenter channelSendLock); SessionExit.Status de cbssh 0.6.10 confirmado data class con javap. No probado en dispositivo.
**Completed**: none
---
## 2026-12-13 14:56 — ClientSSH
**Summary**: refactor-002: movida la máquina de estados SessionState y toda la lógica de auto-reconexión fuera de ConsoleViewModel hacia TerminalBridge/TerminalService con generaciones de transporte y reutilización de DarkTerminalSession (conservando historial y fontSize). Reemplazados los tests de ViewModel por TerminalBridgeStateMachineTest, compilado e instalado en Xiaomi vía ADB.
**Verified**: ./init.sh BUILD SUCCESSFUL (187 unit tests, 0 fallos, incluidos 6 tests de TerminalBridgeStateMachineTest); ./gradlew -PuseCbsshTerminal=true assembleDebug BUILD SUCCESSFUL; adb -s 127.0.0.1:15555 install -r Success; verificado en darkssh_20261213_145524.log del Xiaomi con sesión Arch-2 activa, fontSize preservado y 0 errores.
**Completed**: none
---
## 2026-12-13 13:14 — ClientSSH
**Summary**: feat-028: implementada auto-reconexión automática al volver la red (manejando el race SOCK_DESTROY de Android previo a onLost, cambio de IP Wi-Fi/datos y hasta 3 reintentos con backoff sin auto-reconectar ante exit manual/USER_REQUESTED/auth/host-key) y persistencia del tamaño de fuente del terminal en AppPreferences. Instalado en Xiaomi vía ADB y verificado.
**Verified**: ./init.sh BUILD SUCCESSFUL (187 unit tests, 0 fallos, +6 tests nuevos en ConsoleViewModelAutoReconnectTest); ./gradlew -PuseCbsshTerminal=true assembleDebug BUILD SUCCESSFUL; adb -s 127.0.0.1:15555 install -r Success; verificado en darkssh_20261213_130822.log del Xiaomi con 4 sesiones activas y tamaño de fuente persistido (80x45, 16x32px) sin errores.
**Completed**: none
---
## 2026-12-13 12:35 — ClientSSH
**Summary**: bug-027: code review SSH y diagnóstico en logs reales del Xiaomi 25069PTEBG confirmaron crashes TerminalBuffer.setChar() por mutación de TerminalEmulator desde IO, doble dispatchDisconnect no atómico y keepalive unidireccional SSH_MSG_IGNORE. Implementados: cola Main-thread en DarkTerminalSession, watchdog ping bidireccional en CbsshTerminalTransport + probe post-restauración en TerminalBridge y SSH, write timeout 15s sin tragar IOException, dispatchDisconnect atómico, cleanup de prompts en finally y asignación de connectionJob. Instalado y verificado en dispositivo vía ADB.
**Verified**: ./init.sh BUILD SUCCESSFUL (181 unit tests, 0 fallos, +6 tests nuevos); ./gradlew -PuseCbsshTerminal=true assembleDebug BUILD SUCCESSFUL; adb -s 127.0.0.1:15555 install -r Success; verificado en logcat/cache/logs del Xiaomi (PID 2656): TerminalEmulator corre en hilo Main (TID=2656), 8 zooms seguidos sin excepciones, 0 warnings/errores en darkssh_20261213_123230.log y sesión Arch-2 activa con ping@openssh.com.
**Completed**: none
---
## 2026-12-08 09:09 — ClientSSH
**Summary**: bug-026: reproducido en Xiaomi que la rotación recreaba MainActivity y MainScreen volvía a Hosts (selectedTab con remember) aunque las sesiones SSH seguían vivas. Fix: configChanges en MainActivity y rememberSaveable para el estado de navegación. Commit 928a267e. Falta confirmar en dispositivo desbloqueado.
**Verified**: Repro previo con adb settings user_rotation + logs/screenshots (sesiones vivas, UI en Hosts); ./init.sh BUILD SUCCESSFUL con 175 unit tests y 0 fallos; assembleDebug -PuseCbsshTerminal=true instalado con adb install -r. La verificación de rotación después del fix NO se completó porque el teléfono estaba bloqueado (screencaps en negro).
**Completed**: none
---
## 2026-12-02 22:26 — ClientSSH
**Summary**: Bloque B completado: migrados PubkeyUtils, GeneratePubkeyViewModel y PubkeyListViewModel de Trilead a cbssh 0.6.10 (SshKeys + SshSigning), con fallback Ed25519 RFC 8410 para Android API 24-32 y eliminada la opción DSA de GeneratePubkeyScreen; añadidos 6 unit tests en PubkeyUtilsTest. Ya no quedan imports de com.trilead fuera de SSH.kt y OsDetector(Connection). SSH.kt/Trilead intacto y por defecto.
**Verified**: ./init.sh BUILD SUCCESSFUL (175 unit tests, 0 fallos; +6 en PubkeyUtilsTest), ./gradlew integrationTest BUILD SUCCESSFUL (25/25 Docker OpenSSH), ./gradlew -PuseCbsshTerminal=true assembleDebug, ./gradlew assembleDebug y ./gradlew assembleRelease (R8) BUILD SUCCESSFUL, grep com.trilead solo muestra SSH.kt y OsDetector.kt:46, git diff SSH.kt vacío.
**Completed**: none
---
## 2026-12-02 22:16 — ClientSSH
**Summary**: Bloque A completado: pulida la configuración de cbssh 0.6.10 en CbsshTerminalTransport y SftpClient2 (handshakeTimeoutMs=0L con withNetworkDeadline(prompting), log de algoritmos negociados en terminal, SshClientConfig unificado en SftpClient2 con TextSanitizer, sftpWindowSize=16 MiB, eliminación de rekeyBytesLimit=8 GiB obsoleto y rethrow de CancellationException) + SftpClient2ConfigTest. SSH.kt/Trilead intacto y por defecto.
**Verified**: ./init.sh BUILD SUCCESSFUL (169 unit tests, 0 fallos; +2 nuevos en SftpClient2ConfigTest), ./gradlew integrationTest BUILD SUCCESSFUL (25/25 Docker OpenSSH: 15 terminal incl. 4 MFA + 10 SFTP), ./gradlew -PuseCbsshTerminal=true assembleDebug y ./gradlew assembleDebug (Trilead default) BUILD SUCCESSFUL, git diff SSH.kt vacío.
**Completed**: none
---
## 2026-12-02 19:56 — ClientSSH
**Summary**: Paso 1 completado: actualizado cbssh de 0.5.1-SNAPSHOT (mavenLocal) a 0.6.10 oficial de Maven Central (con PR #273 y MFA nativo), eliminado workaround MFA de 0.5.1 (MethodRefreshAuthHandler) y eliminado DsaSshSigner dejando rechazo explícito para claves DSA asignadas; mantenidos los 4 tests Docker de MFA validando 0.6.10 real. SSH.kt/Trilead intacto y por defecto.
**Verified**: ./init.sh BUILD SUCCESSFUL (167 unit tests, 0 fallos), ./gradlew integrationTest BUILD SUCCESSFUL (25/25 Docker OpenSSH: 15 terminal incl. 4 MFA nativos en 0.6.10 + 10 SFTP), ./gradlew -PuseCbsshTerminal=true assembleDebug, ./gradlew assembleDebug y ./gradlew assembleRelease (R8) BUILD SUCCESSFUL, :app:dependencies confirma org.connectbot.sshlib:sshlib:0.6.10 + protocol:0.6.10, git diff SSH.kt vacío.
**Completed**: none
---
## 2026-12-02 19:39 — ClientSSH
**Summary**: Resuelto TODO 1040 en cbssh-terminal sin tocar SSH.kt (Trilead sigue por defecto): (1) soporte MFA publickey+password y publickey+keyboard-interactive en CbsshTerminalTransport y TerminalAuthHandler mediante refresco de métodos tras firma y diferimiento de contraseña en cbssh 0.5.1; (2) soporte explícito de claves DSA RFC 4253 §6.6 en JCA puro (DsaSshSigner); (3) 4 tests reales de MFA contra OpenSSH Docker y 7 unit tests nuevos; (4) cerrados 8 TODOs obsoletos ya validados (204, 220, 227, 283-286, 299). adb 127.0.0.1:15555 offline.
**Verified**: ./init.sh BUILD SUCCESSFUL (172 unit tests, 0 fallos), ./gradlew integrationTest BUILD SUCCESSFUL (25/25 Docker OpenSSH: 15 terminal incl. 4 MFA + 10 SFTP), ./gradlew -PuseCbsshTerminal=true assembleDebug y ./gradlew assembleDebug (default Trilead) BUILD SUCCESSFUL, git diff SSH.kt vacío, feature_list.json JSON válido.
**Completed**: none
---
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

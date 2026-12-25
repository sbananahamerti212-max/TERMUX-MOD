# Auditoria de startup — Termux modificado v1 (somente leitura)

Data: 2026-12-25. Fonte auditada: `~/workspace/termux-mod/repo` (HEAD upstream
`e61a5be` + modificações não commitadas). Nenhum código foi editado, nada foi
compilado, nenhum aparelho/GitHub foi tocado.

## Resumo executivo

O código novo (`com.termux.app.mod.*`) **não tem crash de primeira abertura com
SharedPreferences vazias**: ids do layout existem e os tipos batem, listas
vazias e sessão nula são tratados, e o pacote `mod` não usa nenhuma API
Java 8+ de core library (`Optional`/`stream`/`java.time`/`Objects`/
`String.join` — grep limpo; só lambdas, que o D8 desugara para classes
sintéticas próprias, não para `j$.*`).

O crash de abertura está no **empacotamento**, e o caminho exato é upstream,
antes mesmo de o `ModController` rodar: `ExtraKeysView` usa
`java.util.stream` no construtor (achado 1). Com as classes `j$.*` ausentes
do dex (já provado pelo orquestrador), o app morre com
`NoClassDefFoundError` em **toda** abertura, em qualquer versão do Android,
porque a referência no bytecode já foi reescrita para `j$.*` pelo desugaring
de core library — não importa se o aparelho tem `java.util.stream` nativo.

## O que foi alterado vs upstream (`git diff`)

6 arquivos modificados + pacote novo `app/src/main/java/com/termux/app/mod/`
(`ModController` 1077 linhas, `ModStore`, `BackupManager`, `FtpClient`):

- `app/build.gradle` — só `versionCode 118→119`, `versionName 0.118.0+mod1`.
- `TermuxActivity.java` — campo `mModController`; criação em `onCreate:258-259`
  (depois de `setContentView:220` e `setTerminalToolbarView:250`, antes de
  `startService`/`bindService`); `onPause()` do mod chamado no `onStop:350-351`;
  em `onServiceConnected:416`, `restoreTabsIfAny()` antes do `addNewSession`
  upstream; getter `getModController():888`.
- `activity_termux.xml` — barras de abas/atalhos e status de seleção (detalhe
  no achado 6).
- `TermuxTerminalSessionActivityClient.java` — `MAX_SESSIONS 8→32`.
- `TermuxTerminalViewClient.java` — `onSingleTapUp` consulta
  `handleTap()` antes do comportamento original (null-check presente).
- `terminal-emulator/.../TerminalSession.java` — `WriteListener` opcional em
  `write()`, com try/catch; sem listener é idêntico ao upstream.

**Não alterados**: `TermuxApplication`, `TermuxInstaller`, `TermuxService`,
manifest, pacote/caminhos/nomes. Ou seja: bootstrap, serviço e Application
são 100% upstream — se a v1 não abre, não é por mudança neles, é por
empacotamento (dex/recursos/assinatura/versionCode) ou pelos pontos de
integração acima.

## Achados por gravidade

### 1. CRÍTICO — `j$.*` ausente mata a abertura em `ExtraKeysView` (upstream, incondicional)

Cadeia exata na primeira abertura:

1. `TermuxActivity.onCreate:250` → `setTerminalToolbarView()` →
   `terminalToolbarViewPager.setAdapter(...)` (`TermuxActivity.java:537`).
2. O `ViewPager` instancia a página 0 →
   `TerminalToolbarViewPager.java:44-50` infla
   `R.layout.view_terminal_toolbar_extra_keys` → construtor de
   `ExtraKeysView`.
3. `termux-shared/.../extrakeys/ExtraKeysView.java:212-216`: construtor chama
   `setSpecialButtons(getDefaultSpecialButtons(this))`.
4. `ExtraKeysView.java:267`:
   `mSpecialButtons.keySet().stream().map(SpecialButton::getKey).collect(Collectors.toSet())`
   (import em `ExtraKeysView.java:20`).

`app/build.gradle:101-106,151` e `termux-shared/build.gradle:53-58,79` têm
`coreLibraryDesugaringEnabled true` + `desugar_jdk_libs:1.1.5`, com
`minSdkVersion=21` (`gradle.properties:18`). Com isso, o D8 reescreve
`java.util.stream.*`/`Collectors` para `j$.util.stream.*` no dex. Se o dex
referencia `j$.*` mas não define nenhuma (provado pelo orquestrador), o passo
4 lança `NoClassDefFoundError: j$.util.stream...` — **antes** de
`new ModController(this)` (`TermuxActivity.java:258`), antes do serviço, antes
do bootstrap. Acontece mesmo com a toolbar escondida (`visibility=gone` no
layout não impede o `setAdapter`/instanciação da página) e em qualquer API,
porque quem falta é a classe `j$`, não a API do aparelho.

Outros consumidores de `j$` no código-fonte (grep em todos os módulos — são
só estes dois arquivos com `stream`):

- `termux-shared/.../extrakeys/ExtraKeyButton.java:107-109` —
  `Arrays.stream(keys)...collect(Collectors.joining(" "))`, executado ao
  parsear botão macro do `extra-keys` (durante a carga das propriedades /
  `TermuxTerminalExtraKeys`, também no startup se houver macro configurada).
- `termux-shared/.../file/filesystem/FileTime.java:92,123` —
  `Objects.requireNonNull` num módulo com desugaring vira referência
  `j$.util.Objects`; fora do caminho de startup, mas quebra quando chamado.
- Dependências (AndroidX/Material/Guava) também podem referenciar `j$.*`;
  a fonte não mostra isso — só a conferência no dex final prova.

Não é problema: `terminal-emulator/.../TerminalEmulator.java:3537`
`Objects.equals` — esse módulo **não** tem core library desugaring, a
referência fica `java.util.Objects` (API 19+, minSdk 21, ok).

**Correção mínima (empacotamento, não código):** incluir as classes do
`desugar_jdk_libs` no dex final (build Gradle normal faz isso; no build
manual, mesclar o dex/jar do desugar). Não desligar o
`coreLibraryDesugaringEnabled` nem reescrever os `stream` do upstream: além
de mexer no original (proibido pela especificação), as dependências
continuariam referenciando `j$.*`. Verificação obrigatória na v2: contar
classes `j$.*` **definidas** no(s) dex > 0 e conferir que toda referência
`j$.*` tem definição correspondente.

### 2. ALTO — `resources.arsc` comprimido (já provado pelo orquestrador)

O oficial é `Stored` (sem compressão) e alinhado. Ressalva de precisão:
`targetSdkVersion=28` (`gradle.properties:19`), então a rejeição automática
de instalação por `resources.arsc` comprimido (regra para targetSdk ≥ 30)
não se aplica necessariamente; ainda assim é defeito de empacotamento a
corrigir na v2 (armazenar sem compressão + zipalign), porque quebra
mapeamento de recursos em alguns aparelhos/OEMs e diverge do oficial.
Não atribuir a ele, sozinho, o "não abre" sem o texto do erro — o achado 1
já explica crash em toda abertura.

### 3. ALTO (condicional) — versionCode 119 e assinatura vs Termux já instalado

`app/build.gradle:46-47`: `versionCode 119`, `versionName "0.118.0+mod1"`.
Se o outro celular tinha a mesma versão antiga do principal (0.118.3,
versionCode 1002, conforme registro), instalar a v1 por cima é **downgrade**
(119 < 1002) e, com assinatura diferente da do Termux instalado, também
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Nesse cenário o erro aparece na
instalação/atualização, não na abertura — e forçar desinstalar apaga
`$PREFIX`/home do aparelho. Não dá para confirmar sem o texto do erro nem
sem ler o aparelho; fica como hipótese a eliminar antes de entregar a v2.

**Correção mínima:** antes de entregar, conferir `versionCode` e assinatura
do Termux instalado no aparelho de destino e gerar a v2 com `versionCode`
maior que o instalado, avisando explicitamente se a assinatura for diferente
(nesse caso não instala por cima sem desinstalar, com perda do ambiente —
decisão do Kobra, nunca automática).

### 4. MÉDIO — `restoreTabsIfAny` sem rede de proteção: exceção vira crash, sem fallback

`TermuxActivity.java:409-421`: o callback do bootstrap só captura
`WindowManager.BadTokenException` em volta de
`restoreTabsIfAny(launchFailsafe)` / `addNewSession(...)`.
`ModController.restoreTabsIfAny:134-161` não tem try/catch: qualquer
`RuntimeException` vinda de `service.createTermuxSession(...)` (que desce
para `TermuxSession.execute`), `setCurrentSession(...)` ou
`rebuildTabBar()` sobe e derruba o app na abertura — e se já criou algumas
abas antes de falhar, nem o fallback `addNewSession` roda.

O que já está certo aqui: serviço nulo/failsafe → `false` (linha 136);
nenhuma aba salva → `false` (linha 138) e o upstream cria a sessão padrão;
todas as criações retornando `null` → `first == null` → retorna `false`
(linha 160) e o fallback roda; índice da aba atual é limitado com
`Math.min` e `getTermuxSession(int)` (`TermuxService.java:886-891`) já
retorna `null` fora dos limites, e `setCurrentSession(null)` é no-op
(`TermuxTerminalSessionActivityClient.java:286-287`). Nome de aba nulo não
ocorre: `ModStore.loadTabs` usa `optString` (retorna `""`) e o construtor de
`Tab` normaliza nulos (`ModStore.java:63-77,36-41`).

Cenário exato de disparo: só com abas salvas em `termux_mod` (segunda
abertura em diante, ou prefs restauradas) **e** uma exceção na criação de
sessão. Na primeira abertura limpa, este caminho nem executa.

**Correção mínima:** try/catch dentro de `restoreTabsIfAny` (logar e retornar
`first != null`), para nunca derrubar a abertura nem bloquear o
`addNewSession` de fallback.

### 5. MÉDIO — cwd salvo sem validação de existência ("erro de caminho" plausível)

`ModController.resolveCwd:163-172` devolve, sem conferir se existe: cwd da
aba → cwd padrão do mod → `getDefaultWorkingDirectory()` das propriedades →
`TERMUX_HOME_DIR_PATH`. Esse caminho vai para
`createTermuxSession(null, null, null, cwd, false, nome)` (linha 144-146;
idem `createTab:315`). `TermuxSession.execute`
(`termux-shared/.../TermuxSession.java:84-87`) só substitui cwd nulo/vazio;
cwd inexistente chega ao `TerminalSession`/JNI, o `chdir` do processo filho
falha e a sessão morre na hora (erro de caminho no terminal / aba que fecha
sozinha). Como `syncWithSessions`/`saveTabsFromSessions` regravam as abas,
o cwd ruim persiste e **toda abertura repete o erro** até apagar as prefs
do mod. O upstream tem o mesmo comportamento para o cwd das propriedades,
mas o mod amplia a superfície: cwd digitado por aba e cwd padrão próprio,
que sobrevivem a troca de aparelho/restauração de backup onde a pasta pode
não existir.

Cenário exato: abas salvas (ou cwd padrão do mod) apontando para pasta
inexistente naquele aparelho. Não explica a primeira abertura limpa no
outro celular (prefs `termux_mod` vazias → `restoreTabsIfAny` retorna
`false`), mas é o candidato mais próximo do relato "erro de caminho" se o
app chegou a abrir alguma vez e salvou estado.

**Correção mínima:** em `resolveCwd`, só aceitar caminho que seja diretório
existente (`new File(p).isDirectory()`), senão cair para o próximo da cadeia
e por fim `TERMUX_HOME_DIR_PATH`. Não apagar o valor salvo (regra de não
apagar); só não usar enquanto não existir.

### 6. BAIXO — layout: ids/tipos corretos; sobreposição visual do status de seleção

`app/src/main/res/layout/activity_termux.xml`:

- `mod_tab_bar` (linha 27) é `LinearLayout` dentro de `mod_tab_scroll`
  (HorizontalScrollView, 40dp, `alignParentTop`); `mod_shortcut_bar`
  (linha 132) é `LinearLayout` dentro de `mod_shortcut_scroll`;
  `mod_selection_status` (linha 113) é `TextView`, `visibility=gone`.
  Os três ids existem e os tipos batem com os campos e `findViewById` de
  `ModController.java:69-71,108-110`. **Sem defeito de crash aqui.**
- Referências `@id/mod_shortcut_scroll` antes da definição `@+id` (linhas
  38, 117 vs 126): o aapt2 resolve; o APK foi gerado, então não é o problema.
- `drawer_layout` com `layout_below=@id/mod_tab_scroll`,
  `layout_above=@id/mod_shortcut_scroll` e `layout_height=match_parent`
  (linhas 35-40): redundante, o RelativeLayout resolve pelas regras;
  sem crash.
- Defeito visual: `mod_selection_status` também é
  `layout_above=@id/mod_shortcut_scroll` (linha 117), mesma âncora do
  `drawer_layout` — quando visível (seleção ligada), ele **sobrepõe** a
  parte inferior do terminal em vez de empurrá-lo. Não quebra abertura;
  corrigir na v2 se quiser (ex.: drawer acima do status, status acima da
  barra de atalhos).
- `rebuildShortcutBar:440-444` ajusta a altura do `LinearLayout` interno
  (44dp padrão) dentro do scroll `wrap_content`: consistente, sem crash.

### 7. BAIXO — poll de sincronização nunca cancelado; lista viva sem cópia

`ModController.onCreate:117-122` agenda `syncWithSessions()` a cada 1s para
sempre; não há `removeCallbacks` em nenhum lugar e o diff em
`TermuxActivity` não chama nada do mod no `onDestroy`. Cada recriação da
activity (rotação, tema) deixa uma cadeia de `Handler` viva retendo a
activity antiga. Na prática o controller velho vira no-op depois que o
`onDestroy` zera `mTermuxService` (`syncWithSessions:204-206` retorna se
serviço nulo), então é vazamento + trabalho inútil, não crash de abertura.

Risco menor associado: `TermuxService.getTermuxSessions():881-883` devolve a
lista viva interna; `syncWithSessions:207-214`, `rebuildTabBar` e
`saveTabsFromSessions:236-246` iteram sem cópia e sem sincronização,
enquanto os mutadores do serviço são `synchronized`. Se uma sessão terminar
fora da thread principal no meio da iteração, `ConcurrentModificationException`
sobe pelo `Handler` sem catch e derruba o app (não é cenário de primeira
abertura; é de uso). Correção mínima: iterar sobre `new ArrayList<>(...)`,
cancelar o poll no `onDestroy` e/ou envolver o corpo do poll em try/catch.

Comportamento (não crash): fechar todas as sessões pelo drawer não limpa as
abas salvas (`saveTabsFromSessions:240` retorna com lista vazia para nunca
apagar na saída) — as abas "ressuscitam" na próxima abertura. E fechar uma
sessão pelo drawer desloca os metadados (cwd/comandos) das abas seguintes,
porque o alinhamento é por índice (`alignTabsWithSessions:225-234`).
Registrar como comportamento conhecido; mudar isso é decisão de
especificação, não correção de crash.

### 8. BAIXO — restauração ignora o teto de sessões

`addNewSession` respeita `MAX_SESSIONS=32`
(`TermuxTerminalSessionActivityClient.java:361-363`), mas
`restoreTabsIfAny:143-152` cria uma sessão por aba salva sem teto. Com
prefs adulteradas/restauradas com centenas de abas, a abertura tentaria
criar centenas de shells. Cenário improvável no uso normal; correção
mínima: limitar a restauração a 32 abas.

## Áreas auditadas sem defeito encontrado

- **`TermuxApplication`** — intocado vs upstream; nada do mod roda nele.
  Sem defeito introduzido.
- **`TermuxActivity.onCreate`** — ordem correta: `setContentView:220` →
  clientes/toolbar → `new ModController` + `onCreate:258-259` → serviço.
  Se `mPreferences == null`, retorna antes (upstream) e o mod nem é criado;
  `onStop:350` e `onServiceConnected:416` têm null-check de `mModController`.
  `getCurrentSession()` (`TermuxActivity.java:908-913`) já trata
  `mTerminalView` nulo.
- **`ModController` construtor (90-95) e `onCreate` (107-123) com prefs
  vazias** — `ModStore.loadShortcuts` sem JSON devolve os 16 atalhos padrão
  (`ModStore.java:91-94,124-143`); `loadTabs` sem JSON devolve lista vazia
  (`ModStore.java:63-65`); JSON corrompido cai no `catch (JSONException)`
  e devolve o que conseguiu ler; defaults numéricos 44/52/0
  (`ModStore.java:182-194`). `rebuildShortcutBar:437-475` trata label
  nula/vazia e `shortcut.value` nulo via `iconForBuffer` (null → `"?"`,
  `ModStore.java:146-147`); `rebuildTabBar:250-293` com serviço nulo usa
  lista vazia, sessão atual nula só afeta o destaque, e restam os botões
  `+`/`⋮`. Nenhum NPE de primeira abertura.
- **`BackupManager` construtor (48-56)** — criado eager no construtor do
  `ModController`, mas só guarda contexto, pega `NotificationManager` com
  null-check e cria canal apenas em API ≥ 26. Sem I/O, sem caminho de
  arquivo, sem crash de abertura.
- **`TermuxInstaller` (bootstrap)** — intocado. Prefixo existente e não
  vazio → `whenDone.run()` imediato (`TermuxInstaller.java:106-112`), sem
  tocar na `.so` do bootstrap. Prefixo ausente/vazio → extrai o zip da
  `libtermux-bootstrap` (`loadZipBytes:378-381`); falha aí é do
  empacotamento da `.so`/zip por arquitetura, fora do código do mod —
  conferir na v2 que a `.so` de cada ABI incluída no universal está
  presente e íntegra, porque é o caminho de primeira abertura em aparelho
  sem Termux prévio (ou após desinstalar).
- **`TermuxService`** — intocado; `onCreate:111-123` upstream.
  `createTermuxSession(String, String[], String, String, boolean, String)`
  (`TermuxService.java:565-571`) recebe os argumentos do mod na ordem certa
  (executável/args/stdin nulos, cwd, failsafe=false, nome da aba como
  `shellName`); retorno `null` é tratado em todos os chamadores do mod.
- **APIs Java 8+ no pacote `mod`** — nenhuma de core library. Lambdas
  (muitas) são desugaradas pelo D8 para classes sintéticas do próprio dex;
  `StandardCharsets` é API 19+; `View.generateViewId()` API 17+;
  `Handler(Looper.getMainLooper())` ok. O mod não adiciona nenhuma
  referência `j$.*` nova.
- **`TerminalSession.WriteListener`** — listener nulo por padrão, chamada
  com try/catch; `attachTracker` (`ModController.java:637-...`) deduplica
  por `mHandle` e trata sessão nula. Sem impacto no startup.

## Traço da primeira abertura limpa (prefs vazias, sem prefixo ou com prefixo)

1. `TermuxApplication.onCreate` (upstream) → `TermuxActivity.onCreate`.
2. `setContentView` infla o layout novo (ids ok) →
   `setTerminalToolbarView:250` → **crash aqui na v1** pelo achado 1
   (`ExtraKeysView:267` → `j$.util.stream` ausente), se o dex estiver como
   provado. Tudo abaixo só acontece com o empacotamento corrigido.
3. `new ModController` + `onCreate:258-259`: barras montadas com padrões,
   aba nenhuma, poll de 1s agendado. Sem crash.
4. `startService`/`bindService` → `onServiceConnected`: sessões vazias →
   `TermuxInstaller.setupBootstrapIfNeeded` → prefixo ok ou extração →
   `restoreTabsIfAny` retorna `false` (sem abas salvas) →
   `addNewSession(false, null)` upstream. Sem crash no código do mod.

Conclusão: corrigidos os achados 1 e 2 (empacotamento) e confirmado o
achado 3 (versionCode/assinatura do aparelho de destino), não há no código
auditado outro defeito que impeça a primeira abertura. Os achados 4, 5, 7
e 8 são endurecimentos baratos para a v2, nessa ordem de prioridade.

## Checklist mínimo de verificação para a v2 (antes de entregar)

1. Dex final: classes `j$.*` definidas > 0; nenhuma referência `j$.*` sem
   definição (inclui dependências).
2. `resources.arsc` armazenado sem compressão e alinhado (zipalign confere).
3. `versionCode` maior que o do Termux instalado no aparelho de destino;
   assinatura conferida e diferença avisada antes, sem desinstalar nada
   por conta própria.
4. `.so` do bootstrap presente para cada ABI do universal; primeira
   abertura testada nos dois cenários: com prefixo existente (instalar por
   cima) e sem prefixo (instalação limpa), provando que abre, cria a
   sessão padrão e mostra as barras.
5. Segunda abertura com abas salvas (nome/cwd/comandos) restaurando sem
   duplicar; cwd salvo inexistente caindo para home sem matar a sessão
   (se o achado 5 for corrigido).

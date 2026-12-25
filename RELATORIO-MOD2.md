# Termux modificado universal — mod2: correção do não-abrir + testes

Data: 2026-12-25. Fonte v2: `~/workspace/termux-mod-v2/repo` (cópia da fonte
v1, que ficou intacta). Build: `~/workspace/termux-mod-v2/manual-build-v2.py`,
logs `build-v2b.log` e `verificacao-mod2.log`. Auditoria de startup:
`AUDITORIA-STARTUP.md`. Testes: `testes/RESULTADOS.md` + `testes/logs/`.
Nada foi enviado a celular nem publicado no GitHub nesta correção.

## APK entregue para teste

- Arquivo: `~/workspace/your_files/Termux-Modificado-universal-mod2.apk`
- Tamanho: **147.372.763 bytes**
- SHA-256: **`787a30c5db9ea25570284d2fad90b728c68faf77429145c9b0772af4c5d4e794`**
- `com.termux`, versionName `0.118.0+mod2`, versionCode **120**,
  minSdk 21, targetSdk 28, ABIs `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`
  (aapt2 dump badging conferido), `sharedUserId="com.termux"`,
  `extractNativeLibs=true`, label/launchable `TermuxActivity`.
- Assinatura: apksigner verify OK, esquemas v1+v2+v3, mesma chave de teste
  do projeto da v1 (certificado SHA-256
  `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`).
  Logo instala **por cima da mod1** (vc 120 > 119, mesma assinatura)
  preservando os dados dela.
- A v1 quebrada não foi apagada nem sobrescrita
  (`Termux-Modificado-universal.apk`, SHA `c06aa33a...`, intacta).

## Causa provada do não-abrir

**Provado (cadeia completa, código + bytecode):**

1. `coreLibraryDesugaringEnabled` ligado (app e termux-shared, minSdk 21)
   faz o D8 reescrever APIs Java 8+ para classes `j$.*`.
2. O build manual da v1 baixou `desugar_jdk_libs` mas **nunca incluiu o jar
   nos inputs do D8**: o dex da v1 referencia muitas `j$.*` e não define
   nenhuma (provado pelo orquestrador com dexdump).
3. Na abertura, antes do código do mod rodar:
   `TermuxActivity.onCreate` → `setTerminalToolbarView` → ViewPager infla
   `ExtraKeysView` → construtor → `setSpecialButtons` usa
   `keySet().stream()...Collectors.toSet()`
   (`termux-shared/.../extrakeys/ExtraKeysView.java:267`), que no dex vira
   `j$.util.stream.*`. Sem a classe definida: **`NoClassDefFoundError` em
   toda abertura, em qualquer Android** — é o "não abre" relatado. O texto
   exato do erro no aparelho é desconhecido; se a mensagem que Kobra viu
   falava de "caminho", pode ter sido outra tela (instalador), mas o crash
   de abertura por `j$` ausente é incondicional no bytecode da v1.
4. Defeito 2 provado: `resources.arsc` (e PNGs) **comprimidos** na v1,
   porque a cópia do `.ap_` recomprimia tudo; no oficial é Stored.
   Ressalva honesta: com targetSdk 28, a rejeição automática de instalação
   por arsc comprimido (regra target≥30) não se aplica necessariamente;
   sozinho ele não explica o não-abrir, mas é desvio do formato oficial e
   foi corrigido.

**Hipótese não provada:** nenhum outro defeito de primeira abertura foi
encontrado no código do mod (auditoria: prefs vazias, ids/tipos do layout,
sessão nula — tudo tratado; pacote `mod` não usa API que vira `j$`).
Bootstrap/serviço/Application/manifest são upstream intocados.

## Correções na v2

Empacotamento (`manual-build-v2.py`):

1. **Dex desugared incluído do jeito do AGP**: app dexado com D8 +
   `--desugared-lib` (configuração 2.1.5) e o jar `desugar_jdk_libs`
   2.1.5 processado com **L8** gerando `classes3.dex` com as classes
   `j$.*` definidas. Par lib+config casado em 2.1.5;
   `app/build.gradle` da cópia v2 atualizado para
   `desugar_jdk_libs:2.1.5` (AGP 8.13.2). Tentativa de jogar o jar como
   input de programa do D8 quebra com NPE interno do D8 (35 e 36,
   1.1.5 e 2.1.5) — por isso L8.
2. **Compressão preservada por entrada** do `.ap_`: `resources.arsc` e
   PNGs Stored, resto como veio; `.so` Stored (legacy packaging,
   `useLegacyPackaging true` + `extractNativeLibs=true`, consistente);
   `zipalign -f -p 4` e verificação `zipalign -c -p 4` OK.
3. **Versão**: versionCode 120 / `0.118.0+mod2` no `build.gradle` da v2 e
   no manifesto binário do APK (patch determinístico: string de mesmo
   comprimento + atributo int único 119→120), conferido com aapt2
   badging e xmltree. Pacote, `sharedUserId`, caminhos, nomes e padrões
   inalterados, como manda a especificação.
4. Multidex: `classes.dex` + `classes2.dex` (app) + `classes3.dex`
   (desugar), sequência sem buracos; minSdk 21 tem multidex nativo.
   R ids conferidos no `resources.arsc` final
   (`mod_tab_bar`/`mod_shortcut_bar`/`mod_selection_status` presentes) e
   R.jar da mesma origem dos recursos. Sem entradas duplicadas no zip.
   Bootstrap `apt-android-7` nas 4 ABIs (12 `.so`, mesmos tamanhos da v1).

Código (mínimo, sem mudar comportamento original):

5. `restoreTabsIfAny`: try/catch por aba e no bloco final — exceção
   restaurando uma aba não derruba mais a abertura.
6. `resolveCwd`: só aceita diretório existente (aba → padrão →
   propriedade → home); caminho salvo inválido não é apagado, só não é
   usado — mata o candidato a "erro de caminho" repetido a cada abertura.
7. Poll de sincronização para quando a activity é destruída; iteração
   sobre cópia da lista de sessões.
8. `parseStartupCommands`: normaliza CRLF/CR antes de separar parágrafos
   (falha real achada pelo harness).
9. `ModStore.loadShortcuts`: lista vazia salva é respeitada (apagar todos
   os atalhos não ressuscita os padrões); padrões só sem chave ou com
   JSON corrompido (falha real achada pelo harness).

## Prova estrutural do APK mod2 (`verificacao-mod2.log`)

- aapt2 badging: `com.termux` vc120 `0.118.0+mod2`, sdk 21/target 28,
  4 ABIs, launchable `TermuxActivity`.
- apksigner verify: v1+v2+v3 verdadeiros, 1 assinante.
- zipalign `-c -p 4`: Verification successful.
- Zip: `resources.arsc` método 0 (Stored), 12 `.so` Stored,
  3 dex, sem duplicadas.
- Dex (dexdump nos 3): **classes `j$` definidas 1410, referenciadas 1238,
  penduradas 0**; `com.termux.*` referenciadas 416, penduradas 0;
  `com.google.*` e `kotlin.*` penduradas 0. Classes-chave definidas:
  TermuxActivity, ModController, ModStore, BackupManager, FtpClient,
  ExtraKeysView, TermuxInstaller, TermuxService. Total 11.611 classes.
  (23 referências `androidx.window.extensions.*` sem definição são as
  APIs opcionais fornecidas pelo sistema em runtime, guardadas por
  checagem — mesmo padrão de qualquer app com WindowManager; não é o
  defeito da v1.)
- A referência que matava a abertura (`ExtraKeysView` →
  `j$.util.stream.*`) agora tem definição no `classes3.dex`.

## Matriz de testes função por função

Legenda: **PASS executável** = rodou de verdade (harness JVM contra as
classes reais compiladas da v2, `testes/run-v2.sh`: **53 PASS / 0 FAIL**;
suite terminal-emulator **147/147**). **Estrutural** = provado no APK/dex.
**Código auditado** = lógica lida e conferida, sem execução possível na VM.
**Só aparelho** = depende de Android/UI/sessão real.

| Função | Teste | Resultado |
|---|---|---|
| Abertura/startup sem crash | Cadeia ExtraKeysView→j$ no dex v2 definida (0 penduradas); auditoria de primeira abertura prefs vazias; harness constrói ModStore/BackupManager sem crash | Estrutural + auditoria. **Sem emulador**: não há `/dev/kvm` nem system-image no SDK, Robolectric não está no local-maven (0 jars) e Java TCP é bloqueado na VM — abertura real só prova em aparelho |
| Abas nomeáveis (segurar clicado, qualquer aba) | UI de diálogo/menu auditada; persistência abaixo | Código auditado; gesto/diálogo só aparelho |
| Persistência abas nome+ordem+cwd+comandos ao reabrir | ModStore salvar→nova instância carregar, incl. emoji/aspas/acentos, reordenar/remover, JSON corrompido→vazio sem crash | **PASS executável** (SharedPreferences fake em memória; disco real do Android só aparelho) |
| Restaurar abas na abertura | restoreTabsIfAny auditado + try/catch novo; cwd validado | Código auditado; sessão real só aparelho |
| Comandos de abertura por parágrafo | parse: exemplo apt update/upgrade, ordem, linhas em branco múltiplas/com espaços, bordas, quebra simples junta, limpar vazio/null, unicode, **CRLF corrigido** | **PASS executável** (53 casos incluem estes). Disparo com Handler/sessão (900/400 ms) só aparelho |
| Caminho inicial padrão e por aba | ModStore default cwd set/get/apagar/null; resolveCwd valida existência | **PASS executável** (store) + código auditado (resolve) |
| Cursor clicável no texto digitado | handleTap auditado: delta de células→setas Left/Right, clamp, ignora mouse-tracking/alternate buffer, fora das linhas de entrada não intercepta; repeat() testado | Código auditado + repeat **PASS**; toque real só aparelho |
| Setas padrão só pelo texto, nunca histórico | executeBuffer: LEFT/RIGHT = ESC[D/C, UP/DOWN = repetir Left/Right `columns` vezes (clamp do editor de linha), sem ESC[A/B | Código auditado (sequências exatas conferidas) |
| Setinhas separadas de histórico | HIST_UP/DOWN = ESC[A/B; presentes nos 16 atalhos padrão | **PASS executável** (padrões) + código auditado |
| Atalhos texto literal vs buffer/tecla | Texto `ENTER` vs buffer `ENTER` persistem distintos com label/ordem; executeShortcut despacha texto→writeToSession, buffer→executeBuffer | **PASS executável** (persistência) + código auditado (despacho) |
| Ícones padrão dos buffers | iconForBuffer ENTER/setas/CTRL_C→^C/ALT_x/minúsculo/desconhecido/null | **PASS executável** |
| Adicionar/apagar/reordenar atalhos | Persistência de ordem/remoção; **apagar todos agora persiste vazio (corrigido)**; editor UI auditado | **PASS executável** (store) + UI só aparelho |
| Redimensionar barra | Altura/largura dp persistem (44/52 padrão) | **PASS executável** (store); gesto/slider só aparelho |
| Limpar comando / limpar tudo | CLEAR_CMD = Ctrl-U+Ctrl-K, CLEAR_ALL = Ctrl-L no executeBuffer | Código auditado |
| Seleção por setas por todo o terminal | toggle/moveSelection auditados: âncora no cursor, LEFT/RIGHT cruzam linha, UP/DOWN/PGUP/PGDN limitados ao transcript, status com contagem | Código auditado; sem destaque visual célula a célula (limitação já conhecida da v1), posição vai na barra de status |
| Copiar seleção | copySelection→selectedText (getSelectedText do emulator, coberto pela suite) → clipboard | Código auditado; clipboard real só aparelho |
| Copiar prompt+caminho+comando+saída | Tracker de digitado + busca da linha do último comando no transcript, fallback prompt, saída em progresso incluída; heurística pode pegar ocorrência anterior se comando repetido/editado por histórico (limitação declarada) | Código auditado; transcript/sessão real só aparelho |
| Copiar via Termux:API | copyToClipboard tenta `termux-clipboard-set` do prefixo com PREFIX/HOME/PATH, fallback clipboard Android com toast dizendo a via | Código auditado; depende do addon no aparelho (ver sharedUserId abaixo) |
| Exportar tar home+usr local | tarCreateCommand exato (toybox `-cpf` sem prefixo; ramo GNU `--format=gnu --numeric-owner --xattrs --acls` quando há tar do prefixo); tar equivalente GNU na VM gera `home/`+`usr/` na raiz e restaura idêntico (conteúdo, executável, symlink); export sem `usr` falha via callback sem crash | **PASS executável** (comando + equivalente + erro real). Tar do prefixo/toybox do aparelho só aparelho |
| Importar tar local | Inexistente/vazio→falha via callback sem extrair; válido para na validação toybox sem extrair nada na VM | **PASS executável** parcial; extração real `/system/bin/toybox tar -xvpf` só aparelho |
| Exportar/importar FTP | FtpClient real contra servidor FTP local: upload 200 KB pasta aninhada, download idêntico, size, progresso monotônico, vazio, sobrescrever menor, 550, senha errada 530, anônimo, URL parse/encoding; import FTP baixa p/ cache e apaga temporário; servidor validado por ftplib TCP real (2 PASS) | **PASS executável** com transporte em memória (SocketImpl) porque Java TCP é bloqueado nesta VM (prova no RESULTADOS.md); pilha TCP real e servidor da rede local só aparelho/rede |
| Notificação de progresso | BackupManager cria canal `termux_mod_backup`, notifyProgress/notifyDone; harness confirma canal e notificações 9101/9102 postadas nos caminhos de erro | **PASS executável** (stubs de NotificationManager); exibição real só aparelho |
| Bootstrap/primeira instalação | TermuxInstaller upstream intocado; bootstrap apt-android-7 nas 4 ABIs no APK; variante confere com BuildConfig | Estrutural + código auditado; extração real só aparelho |
| Terminal original funcionando | Suite existente terminal-emulator: **147 testes OK** contra classes v2; diff vs upstream limitado a 6 arquivos + pacote mod | **PASS executável** |

## Limitações honestas

- **Não há prova de abertura em Android real nesta VM**: sem KVM, sem
  system-image de emulador, sem Robolectric local. O que está provado é
  que a causa incondicional do crash da v1 (j$ ausente) foi eliminada e
  conferida no dex final, mais harness/suite executáveis. A primeira
  abertura de verdade continua sendo no aparelho — sem fingir garantia.
- UI (gestos, diálogos, toque, clipboard, notificação exibida), sessão/
  shell real, tar toybox/GNU do prefixo, FTP pela rede local e bootstrap
  extraindo só provam em aparelho.
- Copiar último comando é heurística por texto digitado (comando repetido
  ou editado via histórico pode casar linha anterior); seleção sem
  destaque visual por célula; comandos de abertura por tempo fixo
  (900 ms + 400 ms entre comandos).
- Build continua manual (javac+D8/L8+empacotamento) porque o Gradle
  completo é bloqueado na VM; recursos/R/native vêm dos intermediates
  Gradle da v1, inalterados. Manifesto versionado por patch binário
  verificado, não por relink aapt2.
- `versionCode 120` continua muito abaixo do oficial 0.118.3 (vc1002):
  sobre o oficial **não instala** (downgrade + assinatura diferente).

## Instalação no outro celular

Caso A — outro celular está com a **mod1 quebrada instalada** (cenário
relatado): instalar a mod2 por cima, sem desinstalar nada. Mesma
assinatura, vc 120 > 119, dados preservados. Se a mod1 nunca abriu, o
bootstrap ainda não extraiu: a primeira abertura da mod2 faz a instalação
normal do Termux (extrai `home`/`usr`). Se já havia `home`/`usr` de uso
anterior preservados, eles continuam onde estão — a mod2 não apaga nada.

Caso B — outro celular está com o **oficial 0.118.3**: a mod2 não instala
por cima (downgrade vc120<1002 + assinatura de teste diferente).
Migração segura: exportar backup completo no oficial primeiro
(`TERMUX-COMPLETO.tar` de `home`+`usr`), desinstalar o oficial (isso apaga
`home`/`usr` do aparelho — só fazer com backup conferido fora dele),
instalar a mod2, abrir uma vez e importar o backup nela.

Addons e `sharedUserId`: o manifesto mantém `sharedUserId="com.termux"`,
igual ao original. Addons oficiais (Termux:API, Boot, Widget etc.)
assinados com a chave oficial **não coinstalam** com app de assinatura
diferente sob o mesmo sharedUserId — o Android recusa por assinatura. Na
prática: se os addons oficiais estiverem instalados, a instalação da mod2
pode ser recusada até removê-los; e o `termux-clipboard-set` pode não
funcionar sem o Termux:API compatível — nesse caso o copiar cai para o
clipboard do Android automaticamente, avisando no toast. Isso é
consequência da assinatura de teste, não do pacote/caminhos, que foram
mantidos por especificação.

## Arquivos desta correção

- `repo/` — fonte v2 (build.gradle vc120/mod2/desugar 2.1.5; ModController
  e ModStore com as correções acima)
- `manual-build-v2.py`, `build-v2b.log` — build reproduzível e log
- `verificar-apk.py`, `verificacao-mod2.log` — prova estrutural
- `AUDITORIA-STARTUP.md` — auditoria do caminho de abertura
- `testes/` — harness (53 casos), `run-v2.sh`, `RESULTADOS.md`, logs
- APK: `~/workspace/your_files/Termux-Modificado-universal-mod2.apk`
  (147.372.763 bytes, SHA-256
  `787a30c5db9ea25570284d2fad90b728c68faf77429145c9b0772af4c5d4e794`)

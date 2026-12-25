# Termux modificado — relatório de entrega

Data: 2026-12-25. Base: termux-app oficial, commit `e61a5be` (versão
upstream 0.118.0). Versão do modificado: **0.118.0+mod1**, versionCode 119,
pacote **`com.termux`** (o mesmo do original), mesmos caminhos
(`/data/data/com.termux/files`, `home`, `usr`), mesmos nomes e padrões.
Motor do terminal intacto; as funções foram acrescentadas por cima.

## APK entregue

- Arquivo: `Termux-Modificado-universal.apk`
- Tamanho: 145.357.473 bytes (aprox. 138,6 MiB — grande porque é universal:
  traz o bootstrap das 4 arquiteturas dentro dele)
- SHA-256: `c06aa33a429c48f1b21a71ee24b848b6f5269e66a9e85fb738befa95ed7b40f1`
- Arquiteturas dentro do APK: `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`
  (conferido listando `lib/<abi>/libtermux-bootstrap.so`, `libtermux.so` e
  `liblocal-socket.so` das 4)
- Pacote/versão conferidos com `aapt2 dump badging`:
  `com.termux`, versionCode 119, versionName 0.118.0+mod1, minSdk 21,
  targetSdk 28 (iguais ao original)
- Assinatura: chave de teste do próprio projeto (`testkey_untrusted.jks`),
  verificada com `apksigner verify` (v1+v2+v3). Como a assinatura é
  diferente da do Termux da loja/F-Droid, instalar exige desinstalar o
  original antes — migração: exportar backup, desinstalar, instalar o
  modificado, importar o backup.
- Bootstraps oficiais baixados do termux-packages
  (`bootstrap-2026.02.12-r1+apt.android-7`), SHA-256 conferidos contra os
  valores fixados no `app/build.gradle` oficial — os 4 bateram.

## O que foi implementado, item a item

Código novo em `app/src/main/java/com/termux/app/mod/`
(`ModController`, `ModStore`, `BackupManager`, `FtpClient`), barra de abas e
barra de atalhos no layout `activity_termux.xml`, e ganchos mínimos em
`TermuxActivity`, `TermuxTerminalViewClient` e `TerminalSession`
(ouvinte de escrita). Limite de sessões subiu de 8 para 32.

1. **Abas nomeadas e persistentes** — barra de abas no topo; toque troca de
   aba; segurar clicado numa aba abre edição (nome, caminho inicial,
   comandos de abertura, fechar). Botão `+` cria aba. Nomes/ordem/caminho/
   comandos ficam salvos em SharedPreferences próprio (`termux_mod`); ao
   reabrir o app, inclusive após forçar parada, as abas são recriadas na
   mesma ordem com os mesmos nomes. Histórico e saídas não persistem.
2. **Comandos automáticos ao abrir** — caixa de texto por aba; um comando
   por parágrafo, parágrafo separado por linha em branco executa separado,
   na ordem; botão para limpar. Implementação: espera cerca de 900 ms pelo
   prompt e envia cada comando com Enter, espaçado 400 ms (heurística de
   prontidão do shell — se o shell demorar mais para abrir, o primeiro
   comando pode chegar cedo demais).
3. **Caminho inicial** — caminho padrão configurável para aba nova (apagar
   volta ao padrão do Termux) e caminho específico por aba, usado ao criar
   e ao restaurar a aba.
4. **Cursor clicável e setas** — tocar no texto do comando digitado (linhas
   visuais do comando atual, incluindo continuação por quebra de linha)
   move o cursor do shell para aquele ponto, enviando setas esquerda/direita
   repetidas. Setas padrão da barra (↑ ↓ ← →) só viajam pelo texto do
   comando, nunca chamam histórico; ↑/↓ andam uma linha visual do texto.
   Duas setinhas pequenas separadas (histórico ↑/↓) mandam as setas reais
   de histórico. Programa de tela cheia / mouse tracking não é interceptado.
5. **Barra de atalhos personalizável** — adicionar, apagar, reordenar e
   redimensionar atalhos; tamanho da barra e largura dos botões
   configuráveis. Tipo TEXTO digita literal (ex.: `ENTER` digita "ENTER");
   tipo BUFFER/tecla executa a tecla (`ENTER`, `LEFT`, `RIGHT`, `UP`,
   `DOWN`, etc.) com ícones Unicode padrão incluídos no app. Buffers
   padrão: limpar comando atual, limpar tudo, selecionar, copiar seleção e
   copiar último comando+saída.
   - Selecionar: liga o modo seleção; setas movem o cursor selecionando
     todo o percurso, por todo o terminal inclusive saídas de cima; toque
     define o fim; barra de status mostra tamanho/linha/coluna. Limitação:
     não há destaque visual célula a célula da seleção durante o percurso
     (a barra de status indica a posição).
   - Copiar seleção e copiar último comando+saída usam o mecanismo do
     Termux:API (`$PREFIX/bin/termux-clipboard-set`) quando presente; se
     falhar, usa a área de transferência do Android e avisa no aviso.
   - Copiar último comando: transcrição em texto puro da sessão; o app
     acompanha o texto digitado, procura a última linha contendo esse
     comando (a linha do prompt, com caminho) e copia dela até o fim atual,
     comando e saída juntos, sem separar. Limitação: comando repetido,
     editado por histórico/completion, prompt muito personalizado ou tela
     cheia podem fazer a busca cair numa ocorrência anterior.
6. **Exportar/importar backup completo** — menu com os dois botões, caminho
   em caixa de texto local ou FTP com usuário/senha
   (`ftp://usuario:senha@host:porta/pasta`).
   - Exportar gera `TERMUX-COMPLETO.tar` na pasta destino: tar GNU
     `--format=gnu --numeric-owner --xattrs --acls` de `home`+`usr` em
     `/data/data/com.termux/files` (usa `$PREFIX/bin/tar` se existir, senão
     o toybox do sistema). Arquivo mudando durante o tar: exit 1 do GNU tar
     é aceito como aviso se o tar foi gerado.
   - Importar aceita caminho local ou FTP completo até o `.tar` (FTP baixa
     para cache antes), valida que o tar contém `home`/`usr`, fecha as
     sessões abertas, restaura com `/system/bin/toybox tar` por cima de
     `/data/data/com.termux/files` sem apagar arquivos extras que não
     estejam no tar, e confere `usr/bin/termux-info` no fim. Funciona com
     Termux zerado, sem dependência extra.
   - Notificação com progresso nos dois sentidos (local e FTP).

## Como foi compilado (evidência)

O ambiente de compilação desta máquina bloqueia conexões TCP de processos
Java (o daemon/worker do Gradle não consegue conectar de volta), então o
`assembleDebug` completo do Gradle não roda aqui. O APK foi montado assim,
com o mesmo código-fonte publicado:

- Gradle (AGP mais novo, só localmente) gerou recursos, manifesto mesclado,
  `R.jar`, BuildConfig, assets e as bibliotecas nativas das 4 arquiteturas
  (`externalNativeBuildDebug`); ajustes de DSL feitos só para esse passo
  foram revertidos — o código publicado está com o `build.gradle` oficial
  (AGP 8.13.2) e só a versão alterada.
- `javac` compilou os 4 módulos: terminal-emulator (19 fontes/26 classes),
  terminal-view (8/19), termux-shared (120/195), app (38/77, incluindo o
  código novo do mod).
- D8 gerou `classes.dex` + `classes2.dex` com `--min-api 21` e
  configuração de desugar de biblioteca core. Ressalva: as classes
  desugared `j$.*` não foram incluídas; referências a APIs Java 8+
  (`java.util.function`, `java.time`) continuam como `java.*`, ou seja, na
  prática o APK pede Android 8+ para essas partes (o aparelho de Kobra é
  Android 14). Um build normal pelo Gradle gera isso corretamente.
- Empacotamento manual do `.ap_` de recursos + dex + assets + `lib/<abi>`,
  `zipalign -p 4` e assinatura com a chave de teste do projeto,
  `apksigner verify` OK.

## Testes

- Suíte unitária existente do terminal-emulator: **147 testes, todos
  passando** (JUnit, com stubs mínimos de `SystemClock`/`Base64`/`Log`
  no lugar do Robolectric, que não roda neste ambiente).
- Testes do app que dependem de Robolectric/Android não foram executados.
- **Não foi testado em aparelho físico.** Nada aqui prova comportamento no
  celular de Kobra: abas, toque no cursor, seleção, clipboard via API,
  exportar/importar local e FTP precisam da prova no uso real. O que está
  provado é: compila, empacota, assina, pacote/versão/ABIs conferidos e a
  suíte do emulador verde.

## Publicação no GitHub

Destino pedido: `sbananahamerti212-max/TERMUX-MOD`. A publicação foi
tentada em 2026-12-25 pela integração do GitHub (snapshot de 328 arquivos de
texto, 2.518.361 bytes, mantendo `LICENSE.md`/GPL) e foi **recusada**:

`403 Resource not accessible by integration` em
`POST /repos/sbananahamerti212-max/TERMUX-MOD/git/trees`

O repositório continua só com o commit inicial dele (`f2ac9b7`, README de
29 bytes) — nada foi publicado, nem fonte nem release. A integração também
não tem ferramenta de release, então APK anexado em release não é possível
por esse caminho. O conteúdo está pronto localmente em
`~/workspace/termux-mod/repo` (manifesto em `~/workspace/termux-mod/paths.txt`)
para Kobra decidir o caminho: liberar a integração no repositório, subir
pelo navegador/git com a conta dele, ou receber um ZIP da fonte.

Limitações mesmo se a publicação fosse aceita por esse caminho: a
integração só aceita texto (sem binários), então ícones PNG, `bell.ogg`,
screenshots e `gradle-wrapper.jar` ficariam faltando; e
`app/testkey_untrusted.jks` (chave de assinatura) nunca sobe, por regra de
nunca publicar chave/senha — quem compilar gera a própria ou pega a chave
de teste no repositório oficial do termux-app.

## Atualização mod2 (2026-12-25)

Correção da mod1, que não abria: o dex referenciava classes desugared
`j$.*` sem definir nenhuma (a barra de teclas extras usa `stream()` na
abertura e o bytecode reescrito morria com `NoClassDefFoundError`), e o
`resources.arsc` estava comprimido. Na mod2 (`0.118.0+mod2`,
versionCode 120): dex desugared incluído via L8 com par
`desugar_jdk_libs` + configuração 2.1.5, `resources.arsc`/PNGs Stored,
zipalign verificado, classes `j$` definidas 1410 e referências
penduradas 0. Também: comandos de abertura com CRLF separam igual ao LF,
apagar todos os atalhos mantém a barra vazia, restore de abas protegido
e cwd inicial validado. Testes: harness de funções 53 PASS / 0 FAIL,
suíte terminal-emulator 147/147. Detalhe em `RELATORIO-MOD2.md` e
`AUDITORIA-STARTUP.md`. A fonte completa (352 arquivos) foi publicada
neste repositório em 2026-12-25; a nota acima sobre a recusa inicial da
integração ficou superada (a causa era os arquivos `.github/workflows/`
sem permissão de workflows recusando a árvore inteira).

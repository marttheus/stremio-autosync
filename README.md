# Stremio Subtitle Auto Sync (Just Player fork)

Player externo para o **Stremio no Android TV** que baixa a legenda em português e a
**sincroniza automaticamente com o áudio do vídeo**: antes de começar e durante toda a reprodução.

É um fork do [Just (Video) Player](https://github.com/moneytoo/Player) (Media3/ExoPlayer).
O README original está em [README.just-player.md](README.just-player.md).

> English summary: an external player for Stremio on Android TV that fetches the best Portuguese
> subtitle from OpenSubtitles and aligns it to the video's speech before and during playback.

## Como funciona

1. **O Stremio abre o vídeo no player externo** (`http://127.0.0.1:11470/<infohash>/<arquivo>`), com a posição de retomada.
2. **Busca da legenda**
   - Uma faixa em português embutida no arquivo tem prioridade e é usada direto.
   - Senão, o nome do arquivo vira título, temporada e episódio (inclusive numeração absoluta de anime).
   - O ID do IMDb vem do Cinemeta, o hash do arquivo vem do servidor do Stremio (`/opensubHash`), e a melhor legenda PT-BR/PT vem do OpenSubtitles v3 do Stremio. Não precisa de chave de API.
3. **Sincronização antes do play**
   - O vídeo fica em espera enquanto o áudio a partir do ponto de retomada é lido direto do stream e decodificado.
   - O player calcula a energia da fala (300–3000 Hz, quadros de 50 ms) e correlaciona com os momentos em que há legenda na tela.
   - A busca procura um deslocamento de ±120 s e algumas taxas de quadros (23,976 / 24 / 25).
   - O vídeo começa quando a confiança mínima é atingida: uma checagem forte, ou duas seguidas que concordam. Música e silêncio não dão confiança, então ele continua escutando.
   - **OK** no controle pula a espera.
4. **Sincronização ao vivo**
   - Um "tap" na saída de áudio continua analisando a fala durante o vídeo e faz microajustes.
   - A legenda é desenhada por um overlay próprio, então mudar o tempo não recarrega nem trava o vídeo.
5. **Sem legenda errada**
   - A legenda baixada só aparece depois de sincronizada.
   - Legendas feitas para outra versão do vídeo costumam ter atraso diferente em cada trecho. Por isso o player lembra em quais trechos cada tempo foi conferido.
   - Ao pular para um trecho não conferido, a legenda some até ser sincronizada de novo.

Estilo fixo: legenda amarela, contorno preto, sem fundo.

## Instalação (Android TV)

Pré-requisitos: JDK 21, Android SDK e `adb` com depuração ativada na TV.

```sh
./gradlew assembleLatestUniversalDebug -PabiFilter=armeabi-v7a
adb connect <ip-da-tv>:<porta>
adb install -r app/build/outputs/apk/latestUniversal/debug/*.apk
```

Depois, nas configurações do Stremio, defina o player padrão como **externo** e escolha o
Just Player. Em algumas TVs a opção não aparece no menu; nesse caso, ela pode ser trocada pelas
configurações do app via `adb`.

O app usa o mesmo `applicationId` do Just Player (`com.brouken.player`), então substitui a versão oficial, se ela estiver instalada.

## Limitações

- **Velocidade do torrent:** para sincronizar antes do play, o player precisa baixar o trecho à frente. Se o torrent é mais lento que o vídeo, a espera fica longa. Com dados suficientes, costuma levar uns 40–60 s.
- **Idioma:** só legendas em português (`pob`/`por`). Isso é configurável em `StremioSubtitleFetcher.LANGUAGE_GROUPS`.
- **Áudio:** a captura de áudio desativa o passthrough (AC3/DTS direto para soundbar ou receiver).

## Código

| Arquivo | Função |
|---|---|
| `StremioSubtitleFetcher.java` | Identifica o vídeo, busca e baixa a legenda |
| `autosync/AudioPreSync.java` | Decodifica o áudio à frente e alinha antes do play |
| `autosync/HttpMediaDataSource.java` | Leitura HTTP em blocos de 2 MB para o `MediaExtractor` |
| `autosync/SpeechTracker.java` | Envelope de energia da fala |
| `autosync/SubtitleAligner.java` | Correlação legenda × fala (deslocamento, taxa de quadros, confiança) |
| `autosync/AutoSyncController.java` | Sincronização ao vivo, confirmações e memória por trecho |
| `autosync/SpeechTapAudioSink.java` | Tap no `AudioSink` do player |
| `autosync/SyncedSubtitleOverlay.java` | Desenha a legenda com o tempo ajustado ao vivo |

## Licença

[Unlicense](LICENSE), como o Just Player.

# <img src="docs/logo.png" alt="YouAuto" width="32" align="absmiddle" /> YouAuto

Aplicativo Android gratuito e de código aberto para usar o YouTube no Android Auto, sem afiliação com Google, YouTube ou Android Auto.

> **Aviso de segurança:** use vídeo **somente com o veículo estacionado**. Assistir a vídeos dirigindo é perigoso e pode ser ilegal. Use por sua conta e risco.

## Funcionalidades

- Início, inscrições, histórico, assistir mais tarde, playlists e busca no Android Auto.
- **Modo sem conta por padrão** (sem API Key, Google Cloud, Firebase ou servidor próprio).
- **Ajustar com fundo desfocado** por padrão (sem cortes nem filtros no vídeo), além de *Ajustar*, *Preencher* e *Esticar*, e tela cheia manual.
- Controles de **qualidade** (incluindo 1440p/4K quando disponíveis), **velocidade** e **legendas**.
- Comandos do volante configuráveis: **Avançar / retroceder** (**5 s** padrão; 5, 10, 15 e 30 s) ou **Trocar de vídeo**.
- Controle remoto pelo celular, compartilhamento de links e busca por voz.
- Opcionais e **desativados por padrão**: SponsorBlock, Navegação na tela (Waze / Google Maps, com pré-visualização) e Só áudio em movimento.
- Idiomas do app: **Português (Brasil)** e **Inglês**.
- Logout completo em *Configurações > Privacidade e sessão*.

## Instalação e atualização

O Android Auto oculta o vídeo de apps instalados diretamente ou via `adb`. Instale e atualize pelo **KingInstaller**:

1. Ative **Fontes desconhecidas** em *Android Auto > ⋮ > Configurações do desenvolvedor*.
2. Instale pelo [KingInstaller](https://github.com/fcaronte/KingInstaller/releases) (em Xiaomi/Redmi/POCO ou Android 14+, pode exigir o método Shizuku).

**Limitações e riscos:** o KingInstaller é uma ferramenta de terceiros fora da Play Store, pode exigir permissões avançadas e pode parar de funcionar após atualizações do Android ou do Android Auto.

## Permissões

- `INTERNET` / `ACCESS_NETWORK_STATE`: reprodução online.
- `androidx.car.app.NAVIGATION_TEMPLATES` / `ACCESS_SURFACE`: projeção no Android Auto.
- `POST_NOTIFICATIONS`: opcional (avisos de instalação no Android 13+).
- `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`: opcionais (somente para *Só áudio em movimento*).
- *Acesso às notificações*: opcional e desativado por padrão (somente para *Navegação na tela*).

## Privacidade e limitações

- Sem telemetria, analytics, rastreadores ou servidores próprios.
- WebViews endurecidas (HTTPS obrigatório, sem `addJavascriptInterface`, sem spoofing de User-Agent), `HostValidator`/`ClientPolicy` estritos e `allowBackup="false"`.
- Login opcional por WebView não é OAuth 2.0 oficial; o Google pode recusar login embarcado.
- Limitações do Android Auto: cartão de mídia do Coolwalk mostra apenas miniatura estática; `mapActionStrip` aceita no máximo 4 ações; Google Maps só envia notificações de curva com rota iniciada no celular; sem `CAR_SPEED` para apps fora da Play Store.

## Compilação

Requer JDK 17, Android SDK (`platforms;android-35`) e Node.js.

```bash
node --test app/src/test/js/page_start.test.mjs app/src/test/js/page_scripts.test.mjs
./gradlew testDebugUnitTest lintDebug lintRelease assembleDebug
./gradlew -PenableR8=true -PrequireReleaseSigning=true assembleRelease
```

Credenciais de assinatura devem ser externas ao Git (`YOUAUTO_KEYSTORE_PATH`, `YOUAUTO_KEYSTORE_PASSWORD`, `YOUAUTO_KEY_ALIAS` e `YOUAUTO_KEY_PASSWORD`, ou `keystore.properties` não versionado).
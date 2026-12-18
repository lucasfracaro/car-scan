# Car Scan

Leitor OBD2 para adaptadores **ELM327** (Bluetooth clássico), feito para diagnosticar um
Renault Duster 2.0 16V 4x4 2012/2013 com falha de partida a quente, mas funciona em qualquer carro OBD2.

## App Android

Baixe o APK na aba **Releases** deste repositório (gerado automaticamente pelo GitHub Actions a cada commit)
e instale no celular (permita "instalar apps de fontes desconhecidas").

1. Pareie o ELM327 nas configurações de Bluetooth do Android (senha 1234 ou 0000).
2. Ligue a chave do carro e toque em **Conectar**.

| Botão | O que faz |
|---|---|
| Info | Tensão da bateria, protocolo, chassi, luz de injeção, sensores suportados |
| Falhas | Códigos gravados, pendentes e permanentes da injeção |
| Freeze frame | Valores dos sensores no momento em que a falha foi gravada |
| Ao vivo | Todos os sensores padrão em tempo real, com gravação em CSV |
| Preparar partida | Com o carro funcionando: descobre quais sinais a central responde e guarda, para a Partida começar sem esperar |
| Partida | Modo partida/vigia: RPM em todo ciclo e os demais sinais intercalados por prioridade. Pode ficar ligado enquanto desliga e religa o carro |
| Marcar giro | No modo Partida: toque ao girar a chave e de novo ao soltar (o app pergunta se pegou). Só dentro dessa marcação o app comenta a rotação |
| Renault | Sinais específicos da injeção do Duster (serviço 22) |
| Módulos | Procura ABS, airbag, UCH/imobilizador, painel etc. e lê as falhas de cada um |
| Salvar CSV | Lista as gravações guardadas no app e exporta a escolhida (ou todas as não exportadas) para Downloads/CarScan |
| Varredura completa | Com o carro funcionando: testa todos os sinais do catálogo (até ~1 min). A gravação automática usa essa lista |
| Testar adaptador | Só comandos de leitura: aponta sinais de ELM327 clone e diz se o adaptador faz o que o app precisa |
| Automático | Liga/desliga a gravação automática em segundo plano (notificação fixa com "Marcar partida") |
| Guardar dados | Por quantos dias (3, 7, 15, 30) e até quanto espaço (200 MB a 2 GB) o app guarda as gravações |

### Gravações

Tudo é somente leitura no carro (exceto o botão "Apagar falhas", que pede confirmação). Cada gravação
(Ao vivo, Partida, Renault) vai para disco a cada ciclo, numa pasta própria, e é copiada ao fim para
`Downloads/CarScan/<data>_<modo>/`. Se o Bluetooth cair ou o app fechar no meio, o que já foi lido fica salvo;
uma gravação interrompida é recuperada (marcada como incompleta) na próxima abertura do app.

| Arquivo | Conteúdo |
|---|---|
| `dados.csv` | Uma linha por ciclo, colunas fixas: para cada sinal, o valor e o status da leitura |
| `amostras.csv` | Uma linha por leitura: hora, tentativa, comando, status, valor, latência, erro e resposta bruta do ELM327 |
| `eventos.csv` | Início/fim, tentativas marcadas, perda e retorno da resposta da ECU, desconexão, erros |
| `sessao.properties` | Protocolo, adaptador, celular e status da gravação (COMPLETE ou INCOMPLETE) |

Formato: separador vírgula, decimal com ponto, texto entre aspas quando necessário (independe do idioma do celular).
Célula vazia nunca significa zero: o status ao lado diz o motivo (`NO_DATA`, `TIMEOUT`, `NEGATIVE_RESPONSE`
com o código NRC, `BUS_ERROR`, `ADAPTER_ERROR`, `TRANSPORT_ERROR`, `PARSE_ERROR`, `UNEXPECTED_RESPONSE`, `NOT_SAMPLED`).

### Modo Partida (perfil rápido)

- `010C` (rotação) é lido em todo ciclo. Os outros sinais entram um por ciclo, conforme a prioridade:
  ATRV e `0142` a cada ~250 ms; sincronismo `2016`/`2014` ~300 ms; `2161`, `2162`, `2005` ~500 ms;
  `200E`, `2010`, `281C` ~1 s; `2021`, `2022` ~2 s; temperaturas ~5 s; `2008`, `FD8B` ~10 s.
- Sinal que não responde 3 vezes seguidas passa a ser lido cada vez menos (até 30 s), para não roubar tempo da rotação.
- Se o `010C` para de responder, o app considera a ECU em silêncio: fora de uma tentativa marcada isso é tratado
  como chave desligada (normal); durante uma tentativa vira alerta, e o app confirma com `0100` e reenvia o cabeçalho.
- Se o Bluetooth cai, o app tenta reconectar até 3 vezes (1 s, 3 s, 10 s) e continua na mesma gravação.
- O resumo mostra leituras de RPM por segundo e o maior intervalo; abaixo de 2 por segundo, avisa que a resolução é baixa.

### Gravação automática

Escolha o adaptador uma vez em **Conectar** e toque em **Automático**. O app passa a rodar em segundo plano
(com notificação fixa), tenta achar o ELM327 a cada minuto e, quando a central responde, grava sozinho com o
perfil da **Varredura completa** (ou o da Preparar partida, ou só rotação e tensão se nenhum existir). A gravação
continua por 30 minutos com a central em silêncio (parada curta: abastecimento, mercado) e fecha depois disso ou
quando o adaptador sai do alcance. Cada gravação guarda também as falhas (modos 03/07/0A, sem apagar) no início e
no fim (`falhas.csv`) e um `resumo.txt`. O limite de dias/espaço é aplicado depois de cada gravação.

Cuidados: o ELM327 fica ligado na tomada OBD e consome a bateria do carro; com o carro parado por dias, tire-o.
Depois de uma parada longa (mais de 30 min), o app leva até ~5 s para perceber a chave ligada.

### Teste do adaptador

Não existe como provar que um ELM327 é original. O teste aponta sinais claros de clone: versões que a Elm
Electronics nunca lançou (1.4a, 1.5) e comandos de leitura que a versão informada deveria aceitar (AT@1, AT@2,
ATPPS, ATIGN, ATRD). Também reconhece chips STN (OBDLink). Nada é gravado no adaptador.

## Programa para computador

`desktop/obd_scan.py` tem a mesma lógica do app Android, pelo terminal (Windows, Linux ou Mac):
mesmos status por leitura, mesma gravação em disco, mesma análise prudente da partida, preparação,
teste do adaptador e gravação automática. Requer Python 3.8+ e `pip install pyserial`.

```
python desktop/obd_scan.py --port COM5 testar-adaptador   # clone? faz o que o programa precisa?
python desktop/obd_scan.py --port COM5 preparar           # com o carro funcionando (uma vez)
python desktop/obd_scan.py --port COM5 partida            # Enter ao girar a chave, Enter ao soltar
python desktop/obd_scan.py --port COM5 varredura          # todos os sinais (para o modo automático)
python desktop/obd_scan.py --port COM5 auto --dias 7 --mb 500
python desktop/obd_scan.py sessoes                        # lista as gravações
```

`--port` aceita `COM5` (Windows, Bluetooth pareado ou USB), `/dev/rfcomm0` (Linux), `/dev/tty.OBDII` (Mac) ou
`socket://192.168.0.10:35000` (ELM327 Wi-Fi). Outros comandos: `info`, `dtc`, `freeze`, `live`, `renault`,
`modules`, `raw` e `clear` (este só apaga falhas depois de você digitar APAGAR; nenhum outro comando usa o modo 04).

- **Gravações**: uma pasta por sessão em `~/CarScan/sessoes` (mude com `--pasta`), com os mesmos arquivos do app
  (`dados.csv`, `amostras.csv`, `eventos.csv`, `falhas.csv`, `resumo.txt`, `sessao.properties`). Ctrl+C para e
  fecha os arquivos; se o programa for fechado à força, a sessão é marcada como incompleta na próxima execução,
  com os dados preservados.
- **Partida**: lê a rotação em todo ciclo e os outros sinais intercalados por prioridade. Enter marca o início e o
  fim do giro e o programa pergunta se pegou (p/n/i). Se a porta cair, tenta reconectar 3 vezes (1, 3 e 10 s).
- **Automático**: deixe o notebook ligado no carro com o programa aberto. Ele tenta abrir a porta a cada minuto,
  começa a gravar quando a central responde, fecha o arquivo depois de 30 min sem resposta e apaga as gravações
  mais velhas que `--dias` (3, 7, 15 ou 30) ou além de `--mb` (200, 500, 1000 ou 2000).

Testes: `cd desktop && python -m unittest discover -s tests -t .` (não precisam de adaptador nem de pyserial).

## Créditos

Os sinais Renault vêm do [OBDb/Renault-Duster](https://github.com/OBDb/Renault-Duster),
licença [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). A base foi montada
principalmente com Dusters europeus; nem todos os comandos podem responder na central brasileira.

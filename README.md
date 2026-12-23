# Car Scan

Leitor OBD2 para adaptadores **ELM327** (Bluetooth clássico), feito para diagnosticar um
Renault Duster 2.0 16V 4x4 2012/2013 com falha de partida a quente, mas funciona em qualquer carro OBD2.

## App Android

Baixe o APK na aba **Releases** deste repositório (gerado automaticamente pelo GitHub Actions a cada commit)
e instale no celular (permita "instalar apps de fontes desconhecidas").

1. Pareie o ELM327 nas configurações de Bluetooth do Android (senha 1234 ou 0000).
2. Ligue a chave do carro e toque em **Conectar**. A leitura **Renault** (completa) começa sozinha e já grava.
   Os outros botões encerram essa leitura e assumem o lugar dela (menos com um giro marcado).

| Botão | O que faz |
|---|---|
| Renault | **Leitura padrão**: rotação, tensões, sensores comuns e todos os sinais da injeção do Duster (serviço 22) numa gravação só |
| Info | Tensão da bateria, protocolo, chassi, luz de injeção, sensores suportados |
| Falhas | Códigos gravados, pendentes e permanentes da injeção |
| Freeze frame | Valores dos sensores no momento em que a falha foi gravada |
| Ao vivo | Todos os sensores padrão em tempo real, com gravação em CSV |
| Preparar partida | Com o carro funcionando: descobre quais sinais a central responde e guarda, para a Partida começar sem esperar |
| Partida | Modo partida/vigia: RPM em todo ciclo e os demais sinais intercalados por prioridade. Pode ficar ligado enquanto desliga e religa o carro |
| Marcar giro | Nos modos Renault e Partida: toque ao girar a chave e de novo ao soltar (o app pergunta se pegou). Só dentro dessa marcação o app comenta a rotação |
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

### Modo Renault (leitura padrão)

- Na primeira vez no carro, descobre quais sinais a central responde (até 1 min) e guarda a lista, que também serve
  para a Partida e para a gravação automática. Depois começa a gravar direto.
- A rotação é lida em toda linha. Os outros sinais têm prioridade pelo quanto mudam: sincronismo, bomba e estado do
  motor a cada ~0,5 s; tensões ~1 s; torque, pressão, sonda e pedal ~1,5 s; contadores e valores programados ~60 s.
  São alvos: com um adaptador lento, todos esticam na mesma proporção.
- Em `dados.csv`, sinal não lido naquela linha fica vazio com status `NOT_SAMPLED`. A tela mostra sempre o último valor
  de cada um, com a idade quando passa de 5 s.
- Tolera desligar a chave e queda do Bluetooth, como o modo Partida.

### Quando o motor gira e não pega

Vale nos modos Renault, Partida e Automático, com ou sem marcação:

- **Foco no giro**: o app reconhece o giro pelo sincronismo (`2016`) com rotação abaixo de 500 e passa a ler só rotação,
  tensão, sincronismo e bomba. A rotação sozinha não serve: com o motor parado a central repete a última que leu.
- **Falhas na hora**: se não pegou, lê logo os códigos da injeção e da UCH (imobilizador), só leitura, antes de você
  desligar a chave. Espere alguns segundos com a chave ligada. Vai para `falhas.csv` (`falha_G1`); módulo que não responde
  aparece como "sem resposta", nunca como "nenhuma falha".
- **Comparação**: cada partida que pega vira a referência. A que falha mostra o que mudou e o próximo teste para o
  mecânico (tela, `resumo.txt` e evento `SPIN_RESULT`). Não é diagnóstico.
- **Sinais a confirmar**: imobilizador (`202D`), partida (`2048`), tempo de injeção (`2804`), bomba (`2862`, `2882`, `2885`,
  `2887`), pós-ignição (`FDE5`) e alimentação 3 (`2023`) vêm de bases de outros Renault/Dacia. Só aparecem se a central
  responder. Não há sinal público conhecido para o relé principal nem para o comando de cada injetor.

### Leitura rápida

Ao começar, o app mede dois atalhos e só usa os que responderem certo e mais rápido neste carro: dizer ao ELM327
quantas respostas esperar (`010C1` em vez de aguardar o prazo) e pedir 3 sinais Renault de uma vez. Adaptador ou
central que não aceita continua no modo comum, sem perder leituras. O resultado aparece na tela e em `eventos.csv`
(`READ_SPEED`), com os milissegundos por sinal antes e depois.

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
(com notificação fixa) e tenta achar o ELM327 (a cada 10 s nos primeiros 5 min sem adaptador, depois a cada
minuto). Com o adaptador conectado, ele fica de **vigia**: lê 0100 e a tensão (ATRV) a cada 2 s e guarda os
últimos 60 s. A gravação começa quando a central responde, quando a tensão cai 1 V ou mais (motor de partida),
quando a tensão sobe para 13,3 V ou mais (alternador) ou quando você toca **Marcar partida** na notificação,
mesmo com a central muda. Os 60 s anteriores entram no arquivo como `PRE_ROLL`. Se o segundo toque (ao soltar a
chave) vier antes de a gravação abrir, a janela marcada fica registrada com o horário real, sem inventar leituras.
Se o adaptador foi conectado com a chave desligada, o app relê o protocolo e a identificação da central quando ela
acorda; sem identificação confirmada, os sinais da preparação (DIDs) esperam a confirmação, e se a central
identificada tiver outra preparação, a gravação continua num novo segmento com ela. O resultado de uma partida
marcada antes de a gravação abrir também vai para a pasta da sessão.

Durante a partida o app lê só rotação, tensão e os sinais da partida (perfil rápido). O perfil completo só volta
com o motor estável (mais de 500 rpm por 5 s). "Central em silêncio" só é registrado depois de confirmar que o
adaptador ainda responde e que a central não respondeu ao 0100; resposta ilegível ou adaptador travado não
contam como silêncio. Ao fim de cada tentativa, a notificação pergunta se pegou (Pegou / Não pegou /
Marcar partida), os botões ficam até a resposta, e ela vai para a gravação certa mesmo depois de fechar. As falhas (modos 03/07/0A, status da luz e
código do freeze frame, sem apagar) são lidas no início, depois de cada tentativa e no fim, só com o motor
funcionando estável (para não ocupar o adaptador no começo de um giro).

A gravação continua por 30 minutos com a central em silêncio e fecha depois disso, quando o adaptador sai do
alcance ou a cada 2 h (o próximo arquivo continua a mesma **cadeia**, com o intervalo entre eles registrado).
Gravações com tentativa que não pegou, inconclusiva, **sem resposta** ou interrompidas ficam **protegidas**: a limpeza por
dias/espaço só as apaga depois de exportadas, e nunca apaga a gravação em andamento.

Cuidados: o ELM327 fica ligado na tomada OBD e consome a bateria do carro; com o carro parado por dias, tire-o.

### Teste do adaptador

Não existe como provar que um ELM327 é original. O teste aponta sinais claros de clone: versões que a Elm
Electronics nunca lançou (1.4a, 1.5) e comandos de leitura que a versão informada deveria aceitar (AT@1, AT@2,
ATPPS, ATIGN, ATRD). Também reconhece chips STN (OBDLink). No fim, testa o modo de economia (ATLP): o
adaptador dorme por uns 2 s (veja se a luz apaga) e é reiniciado; isso mostra se ele aceita dormir por comando.
Nada é gravado no adaptador.

## Programa para computador

`desktop/obd_scan.py` tem a mesma lógica do app Android, pelo terminal (Windows, Linux ou Mac):
mesmos status por leitura, mesma gravação em disco, mesma análise prudente da partida, preparação,
teste do adaptador e gravação automática. Requer Python 3.8+ e `pip install pyserial`.

```
python desktop/obd_scan.py --port COM5                    # leitura padrão (renault): todos os sinais, gravando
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
- **Automático**: deixe o notebook ligado no carro com o programa aberto. Funciona como no app: vigia a tensão e
  o 0100, começa a gravar pela central, pela queda/subida de tensão ou quando você aperta **Enter** (marca a
  partida mesmo com a central muda), pergunta se pegou (p/n/i) ao fim de cada tentativa e apaga as gravações
  mais velhas que `--dias` (3, 7, 15 ou 30) ou além de `--mb` (200, 500, 1000 ou 2000), exceto as protegidas
  ainda não exportadas.

Testes: `cd desktop && python -m unittest discover -s tests -t .` (não precisam de adaptador nem de pyserial).

## Créditos

Os sinais Renault vêm do [OBDb/Renault-Duster](https://github.com/OBDb/Renault-Duster) (os "a confirmar", de
[OBDb/Dacia](https://github.com/OBDb/Dacia) e [OBDb/Renault](https://github.com/OBDb/Renault)),
licença [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). A base foi montada
principalmente com Dusters europeus; nem todos os comandos podem responder na central brasileira.

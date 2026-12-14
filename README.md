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
| Partida | Grava RPM, tensão, temperaturas e o sincronismo Renault enquanto você tenta dar a partida |
| Renault | Sinais específicos da injeção do Duster (serviço 22) |
| Módulos | Procura ABS, airbag, UCH/imobilizador, painel etc. e lê as falhas de cada um |
| Salvar CSV | Salva a última gravação em Downloads/CarScan |

## Programa para computador

`desktop/obd_scan.py` faz o mesmo pelo terminal (Windows, Linux ou Mac). Requer `pip install pyserial`.

```
python desktop/obd_scan.py --port COM5 partida
python desktop/obd_scan.py --port /dev/rfcomm0 renault
```

## Créditos

Os sinais Renault vêm do [OBDb/Renault-Duster](https://github.com/OBDb/Renault-Duster),
licença [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). A base foi montada
principalmente com Dusters europeus; nem todos os comandos podem responder na central brasileira.

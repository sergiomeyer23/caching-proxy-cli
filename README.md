# caching-proxy-cli

[![CI](https://github.com/sergiomeyer23/caching-proxy-cli/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/sergiomeyer23/caching-proxy-cli/actions/workflows/ci.yml)

Um proxy HTTP de linha de comando, escrito em Java, que guarda em disco as respostas de uma API. Você aponta o proxy para a API e faz as chamadas para ele. Quando uma resposta já está guardada e no prazo, ela volta sem passar pela origem.

Projeto do desafio [Caching Server](https://roadmap.sh/projects/caching-server), do roadmap.sh.

URL do projeto: https://roadmap.sh/projects/caching-server

O cabeçalho `X-Cache` mostra de onde a resposta veio:

| Valor | Significado |
|---|---|
| `MISS` | Veio da origem. |
| `HIT` | Veio do cache. |
| `REVALIDATED` | A resposta guardada tinha vencido, a origem confirmou que nada mudou e o corpo saiu do cache. |
| `BYPASS` | A resposta passou do `--max-body-size` e foi repassada sem ser guardada. |

## Requisitos

- JDK 21 ou mais novo
- Maven 3.9

O programa usa só a biblioteca padrão do Java. O JUnit entra apenas nos testes.

## Build e testes

```bash
mvn clean package
```

O comando compila, roda os testes e gera `target/caching-proxy.jar`. Na primeira vez o Maven precisa de internet para baixar os plugins e o JUnit. Para rodar só os testes, use `mvn test`. O GitHub Actions roda esse mesmo comando em cada push e pull request na `main`.

## Como usar

Ligue o proxy:

```bash
java -jar target/caching-proxy.jar --port 3000 --origin https://dummyjson.com
```

Em outro terminal, faça a mesma chamada duas vezes (no PowerShell, use `curl.exe`):

```bash
curl -i http://localhost:3000/products/1
curl -i http://localhost:3000/products/1
```

A primeira resposta traz `X-Cache: MISS` e a segunda traz `X-Cache: HIT`. O nome do cabeçalho pode aparecer como `X-cache`, o que não muda nada porque cabeçalhos HTTP não diferenciam maiúsculas.

O terminal do proxy registra cada chamada:

```
MISS 200 GET /products/1 (468 ms) | HIT 0, MISS 1, REVALIDATED 0, BYPASS 0
HIT  200 GET /products/1 (3 ms) | HIT 1, MISS 1, REVALIDATED 0, BYPASS 0
```

As mensagens saem em UTF-8. Se os acentos aparecerem trocados no terminal do Windows, rode `chcp 65001` antes de ligar o proxy.

Ao encerrar com Ctrl+C, ele mostra o total de cada resultado, a taxa de acerto e a latência média. A latência vai da chegada do pedido até a resposta ficar pronta para envio. Os números valem para a execução atual e não são salvos.

### Opções

| Opção | O que faz | Padrão |
|---|---|---|
| `--port <porta>` | Porta local, de 1 a 65535 | obrigatória para ligar o proxy |
| `--origin <url>` | API de destino, em http ou https. Pode ter um caminho base, como `https://exemplo.com/api` | obrigatória para ligar o proxy |
| `--ttl <segundos>` | Validade de cada resposta, até um ano | `300` |
| `--cache-dir <pasta>` | Pasta do cache | `.caching-proxy-cache` na sua pasta de usuário |
| `--max-cache-size <MB>` | Espaço máximo das respostas guardadas | `100` |
| `--max-entries <n>` | Quantidade máxima de respostas guardadas | sem limite |
| `--respect-cache-control` | Obedece `no-store`, `no-cache` e `max-age` da origem | desligado |
| `--max-body-size <MB>` | Maior resposta que vai para o cache, de 1 a 1024 | `10` |
| `--sensitive-headers <lista>` | Cabeçalhos privados extras, separados por vírgula e sem espaços | nenhum |
| `--clear-cache` | Apaga as respostas guardadas e encerra | |
| `--help` | Mostra a ajuda | |

TTL de um minuto e cache em uma pasta do projeto:

```bash
java -jar target/caching-proxy.jar --port 3000 --origin https://dummyjson.com --ttl 60 --cache-dir .caching-proxy-cache
```

### Limpar o cache

```bash
java -jar target/caching-proxy.jar --clear-cache
```

Pode rodar com o proxy ligado em outro terminal: a próxima chamada volta a ser `MISS`. Uma resposta que estava sendo buscada na hora da limpeza ainda pode ser gravada logo depois.

Se você ligou o proxy com `--cache-dir`, passe a mesma pasta na limpeza. O comando só apaga arquivos criados pelo proxy, então outros arquivos da pasta continuam lá.

Cada MB das opções vale 1.048.576 bytes.

## Regras do cache

A chave é o método mais a URL completa na origem, incluindo a query. Duas origens diferentes podem dividir a mesma pasta sem misturar respostas.

O proxy consulta e grava o cache apenas em pedidos `GET`. Os outros métodos vão sempre para a origem e voltam como `MISS`.

Ficam fora do cache:

- pedidos com `Authorization`, `Cookie`, `Range`, `X-API-Key` ou um cabeçalho citado em `--sensitive-headers`;
- respostas com status diferente de 200;
- respostas com `Set-Cookie` ou `Cache-Control: private`;
- respostas cujo `Vary` cita algo além de `Origin` e `Accept-Encoding`.

Esses pedidos vão para a origem e voltam como `MISS`, ou `BYPASS` se a resposta for grande.

Se a sua API usa outro cabeçalho para identificar o usuário, informe o nome. Maiúsculas e minúsculas não fazem diferença:

```bash
java -jar target/caching-proxy.jar --port 3000 --origin https://exemplo.com --sensitive-headers X-Tenant,X-Session-Id
```

### Validade e Cache-Control

Por padrão, quem decide a validade é o `--ttl`, e o proxy ignora `Cache-Control: no-store`, `no-cache` e `max-age`. A `dummyjson.com`, por exemplo, manda `no-store` em respostas de produtos, e obedecer a isso faria toda chamada ser `MISS`.

**Atenção:** nesse modo, use o proxy em desenvolvimento e testes. Não o coloque na frente de uma API com dados sensíveis, principalmente se ela identifica o usuário por um cabeçalho que não está na lista acima ou pela própria URL.

Com `--respect-cache-control`, as regras da resposta mudam:

| Diretiva | O que o proxy faz |
|---|---|
| `no-store` | Não guarda a resposta. |
| `no-cache` | Guarda só se houver `ETag` ou `Last-Modified` e revalida em toda chamada. |
| `max-age=N` | A resposta vale N segundos, no lugar do `--ttl`, até um ano. O valor do cabeçalho `Age` é descontado. `max-age=0` funciona como `no-cache`. |
| nenhuma delas | Vale o `--ttl`. |

O proxy não lê `s-maxage` nem `Expires`, e o `Cache-Control` enviado pelo cliente não muda o uso do cache. As regras valem no momento da gravação. Se você ligar a opção em uma pasta que já tem respostas, limpe o cache antes.

### Revalidação

Uma resposta vencida que tem `ETag` ou `Last-Modified` continua no disco. Na chamada seguinte, o proxy envia `If-None-Match`, `If-Modified-Since` ou os dois, no lugar das condições que o cliente tenha mandado.

- Se a origem responder `304 Not Modified`, o proxy renova a validade e devolve o corpo guardado com `X-Cache: REVALIDATED`. A origem não envia o corpo de novo.
- Se vier uma resposta nova que possa ser guardada, ela substitui a antiga.
- Se vier outro resultado abaixo de 500 que não possa ser guardado, a antiga é apagada.
- Com erro 5xx ou falha de conexão, o cliente recebe o erro. A antiga fica para a próxima tentativa e não é servida sem a confirmação da origem.

Isso vale com ou sem `--respect-cache-control`. As respostas vencidas sem `ETag` e sem `Last-Modified` são apagadas quando alguém as pede de novo e também quando o proxy liga.

### Limite do cache em disco

Quando o cache passa de `--max-cache-size` ou de `--max-entries`, o proxy apaga primeiro as respostas usadas há mais tempo (LRU). Um `HIT` e uma revalidação contam como uso. O momento do último uso fica na data de modificação do arquivo.

Uma resposta maior que o cache inteiro não é guardada. O limite considera os arquivos de respostas, incluindo cabeçalhos e entradas vencidas. Os arquivos temporários de gravação ficam fora da conta. Se dois proxies dividirem a pasta, cada um aplica o próprio limite quando grava.

### Respostas grandes

Uma resposta com corpo maior que `--max-body-size` é repassada em partes ao cliente, com `X-Cache: BYPASS`, e não vai para o cache. Quando a origem informa o `Content-Length`, o repasse começa logo. Sem esse cabeçalho, o proxy primeiro lê até o limite para descobrir o tamanho e depois repassa o resto. Cada pedido simultâneo pode ocupar um pouco mais que o limite na memória, por isso aumente o valor com cuidado.

Se a transferência falhar no meio, o proxy derruba a conexão. Assim o cliente recebe um erro e não confunde o arquivo cortado com um completo.

## Métricas

`GET /__proxy/metrics` é respondido pelo próprio proxy. O pedido não vai para a origem e não entra nas contagens. Outros métodos nesse caminho recebem 405. Se a sua API tiver o mesmo caminho, ele não fica acessível pelo proxy.

```bash
curl http://localhost:3000/__proxy/metrics
```

```json
{"hits":1,"misses":9,"revalidated":1,"bypasses":0,"hitRate":0.1818,"avgLatencyMs":158.647,"cachedEntries":5,"cacheSizeBytes":13235}
```

| Campo | Significado |
|---|---|
| `hits`, `misses`, `revalidated`, `bypasses` | Total de respostas de cada tipo. Erros gerados pelo proxy, como 502 e 504, não entram. |
| `hitRate` | De 0 a 1: `hits` mais `revalidated`, divididos pela soma dos quatro contadores. |
| `avgLatencyMs` | Tempo médio entre a chegada do pedido e a resposta pronta para envio. Em um `BYPASS`, não inclui o tempo de repassar o corpo. |
| `cachedEntries` | Respostas no disco agora, incluindo as vencidas que ainda não foram apagadas. |
| `cacheSizeBytes` | Espaço ocupado por essas respostas. |

Os contadores recomeçam quando o proxy liga. Os dois campos do cache são lidos da pasta a cada consulta.

## Limitações

- O proxy escuta somente no seu computador (`localhost`).
- O corpo dos pedidos enviados pelo cliente é carregado inteiro na memória.
- Streaming contínuo, como Server-Sent Events, não funciona bem: sem `Content-Length`, o cliente só começa a receber quando o corpo passa do limite ou termina.
- Cada gravação percorre a pasta do cache para aplicar o limite. Com dezenas de milhares de respostas, isso fica lento.
- Duas chamadas simultâneas a uma URL ainda sem cache podem ir as duas para a origem.
- Os cabeçalhos `Accept-Encoding` e, nos pedidos `GET`, `Origin` não são repassados. Uma aplicação no navegador que dependa de uma resposta CORS específica para o seu endereço pode não funcionar.
- Redirecionamentos são devolvidos ao cliente sem alteração.
- Caminhos que começam com `//` recebem erro 400 do servidor HTTP do Java.

Se a origem não responder, o proxy devolve 502. Se ela demorar mais de 30 segundos para começar a responder, devolve 504.

## Organização do código

Em `src/main/java/io/github/sergiomeyer23/cachingproxy`:

| Pacote ou classe | Responsabilidade |
|---|---|
| `cli` | Leitura e validação dos argumentos |
| `config` | Configuração imutável do proxy |
| `cache` | Gravação em disco, validade e métricas |
| `http` | Servidor local e chamadas à origem |
| `Main` | Ponto de entrada |

## Licença

MIT. Veja o arquivo [LICENSE](LICENSE).

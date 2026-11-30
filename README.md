# caching-proxy-cli

Um proxy HTTP de linha de comando, escrito em Java, que guarda em disco as respostas de uma API. Você aponta o proxy para a API e faz as chamadas para ele. Quando uma resposta já está guardada e no prazo, ela volta sem passar pela origem.

O cabeçalho `X-Cache` mostra de onde a resposta veio:

| Valor | Significado |
|---|---|
| `MISS` | Veio da origem. |
| `HIT` | Veio do cache. |

## Requisitos

- JDK 21 ou mais novo
- Maven 3.9

O programa usa só a biblioteca padrão do Java. O JUnit entra apenas nos testes.

## Build e testes

```bash
mvn clean package
```

O comando compila, roda os testes e gera `target/caching-proxy.jar`. Na primeira vez o Maven precisa de internet para baixar os plugins e o JUnit. Para rodar só os testes, use `mvn test`.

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
MISS 200 GET /products/1 (338 ms) | HIT 0, MISS 1
HIT  200 GET /products/1 (0 ms) | HIT 1, MISS 1
```

Ao encerrar com Ctrl+C, ele mostra o total de HIT e MISS, a taxa de acerto e a latência média. A latência vai da chegada do pedido até a resposta ficar pronta para envio. Os números valem para a execução atual e não são salvos.

### Opções

| Opção | O que faz | Padrão |
|---|---|---|
| `--port <porta>` | Porta local, de 1 a 65535 | obrigatória para ligar o proxy |
| `--origin <url>` | API de destino, em http ou https. Pode ter um caminho base, como `https://exemplo.com/api` | obrigatória para ligar o proxy |
| `--ttl <segundos>` | Validade de cada resposta, até um ano | `300` |
| `--cache-dir <pasta>` | Pasta do cache | `.caching-proxy-cache` na sua pasta de usuário |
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

## Regras do cache

A chave é o método mais a URL completa na origem, incluindo a query. Duas origens diferentes podem dividir a mesma pasta sem misturar respostas.

O proxy consulta e grava o cache apenas em pedidos `GET`. Os outros métodos vão sempre para a origem e voltam como `MISS`.

Ficam fora do cache:

- pedidos com `Authorization`, `Cookie` ou `Range`;
- respostas com status diferente de 200;
- respostas com `Set-Cookie` ou `Cache-Control: private`;
- respostas cujo `Vary` cita algo além de `Origin` e `Accept-Encoding`.

**Atenção:** o proxy ignora `Cache-Control: no-store`, `no-cache` e `max-age`. Quem decide a validade é o `--ttl`. A `dummyjson.com`, por exemplo, manda `no-store` em respostas de produtos, e obedecer a isso faria toda chamada ser `MISS`. Por isso, use o proxy em desenvolvimento e testes. Não o coloque na frente de uma API com dados sensíveis, principalmente se ela identifica o usuário por um cabeçalho próprio, como `X-API-Key`, ou pela própria URL.

Respostas vencidas são apagadas quando alguém as pede de novo e também quando o proxy liga.

## Limitações

- O proxy escuta somente no seu computador (`localhost`).
- Cada corpo de pedido e de resposta é carregado inteiro na memória, o que não serve para arquivos grandes ou streaming.
- O cache não tem limite de tamanho em disco.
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

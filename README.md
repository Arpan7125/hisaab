# Hisaab

A payments service that keeps its books right when messages arrive twice, come in at the same moment, or are cut off halfway.
*Hisaab* (हिसाब) is the Hindi word for accounts, or for settling them.

![An account book with four people, and a list of payments that were booked, repeated or refused](docs/screenshot.png)

> Written from scratch in January 2027 with AI help (Claude).

## Try it

**Live demo:** https://hisaab-demo.onrender.com (the first load can take a minute, because the free server sleeps when nobody uses it)

The demo has four made-up people and buttons that cause trouble on purpose. With Java 21 and Maven:

```
mvn package
java -jar target/hisaab.jar --spring.profiles.active=demo
```

Open http://localhost:8080. The demo runs the real bookkeeping code. It simulates the message queue and keeps the books in memory.

## What it promises

| When this happens | The books do this | Shown by |
| --- | --- | --- |
| A payment arrives twice | It counts once. Its ID is stored in the same transaction as the money. | `countsARepeatedPaymentOnce`, `aMessageDeliveredThreeTimesCountsOnce` |
| Twelve payments try to spend the same money at once | One succeeds, the rest are refused. Accounts are locked in a fixed order. | `theSameMoneyIsNotSpentTwice` |
| The service dies halfway through a payment | Nothing is left behind, and Kafka delivers the payment again. | `aFailureHalfwayLeavesNothingBehind`, and the GitHub check that kills the service and waits for every payment it had taken in |
| The database is away | The API still takes payments, and they wait in Kafka until it is back. | `paymentsWaitWhileTheDatabaseIsAway`, and a GitHub check that stops the database |
| A message is broken | A note of it goes to the topic `payments.set-aside`, and the rest goes on. | `badMessagesAreSetAsideAndTheRestGoesOn` |

Money is counted in paise, as whole numbers. Every payment has two entries that add up to zero, and `GET /api/check` compares every balance with its entries.

## Run the full service

This starts it with PostgreSQL and Kafka in Docker:

```
export HISAAB_KEY=$(openssl rand -hex 24)
docker compose up --build
```

```
curl -H "Authorization: Bearer $HISAAB_KEY" localhost:8080/api/accounts -d '{"id":"asha","name":"Asha","opening":"1000.00"}'
curl -H "Authorization: Bearer $HISAAB_KEY" localhost:8080/api/accounts -d '{"id":"bilal","name":"Bilal","opening":"0"}'
curl -H "Authorization: Bearer $HISAAB_KEY" localhost:8080/api/payments -d '{"id":"rent-jan","from":"asha","to":"bilal","amount":"250.50"}'
curl -H "Authorization: Bearer $HISAAB_KEY" localhost:8080/api/payments/rent-jan
```

`POST /api/payments` answers `202` once Kafka has the payment. Whether the money moved is asked with `GET`. After an unclear answer, send the payment again with the same ID. Compare the details in the answer too: if somebody else used the ID first, it shows their payment.

Other programs can also write payments straight to the topic `payments`, as JSON in the form shown above.

## What it does not do

- It is a learning project. Don't put real money in it.
- One key opens everything, and whoever can write to the Kafka topic can move money. There are no users or roles.
- One currency, no fees, and no way to cancel a payment except paying it back.
- A refused payment stays refused. To try again, use a new ID. Payments from different people may be booked in another order than they were sent, so wait until money has arrived (`done`) before you pass it on.
- `/health` says that the service runs, not that the database and Kafka do.
- Nobody is told about messages that were set aside. Something has to watch that topic.

## Tests

`mvn verify` runs them with a real Kafka broker inside the test and the books in H2. On GitHub, the bookkeeping tests run on PostgreSQL, and a second check runs the service, PostgreSQL and Kafka together and kills the service while payments come in.

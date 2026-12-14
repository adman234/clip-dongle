/* See lf_card.h. All timing is done by hardware, so Bluetooth interrupts
 * can't disturb it: PWM0 plays the carrier and its gaps from RAM (one value
 * per 8 us carrier cycle), and the SAADC samples on its own timer into RAM. */
#include "lf_card.h"

#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/sys/byteorder.h>

#include <hal/nrf_gpio.h>
#include <soc.h>

#include "ble_clip.h"

LOG_MODULE_REGISTER(lf_card, LOG_LEVEL_INF);

/* Chameleon Ultra pins. The board file holds them all in the "off" state. */
#define PIN_CARRIER NRF_GPIO_PIN_MAP(0, 31)      /* antenna driver, high = on */
#define PIN_READER_POWER NRF_GPIO_PIN_MAP(1, 15) /* reader amplifier, high = on */
#define PIN_FIELD_LED NRF_GPIO_PIN_MAP(1, 1)     /* low = lit */
#define SIGNAL_AIN SAADC_CH_PSELP_PSELP_AnalogInput5 /* P0.29, amplifier out */

#define CYCLE_US 8
/* 16 MHz / 128 = 125 kHz. Bit 15 makes the output start high; 0 cycles = low. */
#define PWM_TOP 128
#define CARRIER_ON (0x8000 | (PWM_TOP / 2))
#define CARRIER_OFF 0x8000

#define OP_READ 0x0A
#define OP_SEND 0x0B
#define FRAME_DATA 0x30
#define FRAME_DONE 0x31

#define SAMPLES 8192 /* 262 ms: more than two repeats of the longest card (224 bits) */
#define POWER_UP_MS 20
#define PROGRAM_MS 10 /* a T5577 takes about 6 ms to store a block */

/* The PWM sequence while sending, the samples while reading. */
static uint16_t buf[SAMPLES] __aligned(4);
static uint16_t carrier_value; /* PWM reads this from RAM */

static uint8_t job_op;
static uint8_t job_cmd[BLE_CLIP_INBOX_MAX];
static size_t job_len;
static atomic_t busy;
static K_SEM_DEFINE(go, 0, 1);

static void pwm_play(const uint16_t *values, size_t count)
{
	NRF_PWM0->SEQ[0].PTR = (uint32_t)values;
	NRF_PWM0->SEQ[0].CNT = count;
	NRF_PWM0->SEQ[0].REFRESH = 0;
	NRF_PWM0->SEQ[0].ENDDELAY = 0;
	NRF_PWM0->EVENTS_SEQEND[0] = 0;
	__DSB();
	NRF_PWM0->TASKS_SEQSTART[0] = 1;
	/* Afterwards the PWM keeps repeating the last value. */
	k_sleep(K_USEC(count * CYCLE_US + 100));
	while (!NRF_PWM0->EVENTS_SEQEND[0]) {
		k_sleep(K_MSEC(1));
	}
}

static void field_on(void)
{
	nrf_gpio_pin_set(PIN_READER_POWER);
	nrf_gpio_pin_clear(PIN_FIELD_LED);

	NRF_PWM0->PSEL.OUT[0] = PIN_CARRIER;
	for (int i = 1; i < 4; i++) {
		NRF_PWM0->PSEL.OUT[i] = 0xFFFFFFFF;
	}
	NRF_PWM0->ENABLE = 1;
	NRF_PWM0->MODE = PWM_MODE_UPDOWN_Up;
	NRF_PWM0->PRESCALER = PWM_PRESCALER_PRESCALER_DIV_1;
	NRF_PWM0->COUNTERTOP = PWM_TOP;
	NRF_PWM0->LOOP = 0;
	NRF_PWM0->SHORTS = 0;
	NRF_PWM0->INTENCLR = 0xFFFFFFFF;
	NRF_PWM0->DECODER = (PWM_DECODER_LOAD_Common << PWM_DECODER_LOAD_Pos) |
			    (PWM_DECODER_MODE_RefreshCount << PWM_DECODER_MODE_Pos);
	carrier_value = CARRIER_ON;
	pwm_play(&carrier_value, 1);
	k_sleep(K_MSEC(POWER_UP_MS));
}

static void field_off(void)
{
	carrier_value = CARRIER_OFF;
	pwm_play(&carrier_value, 1);
	NRF_PWM0->EVENTS_STOPPED = 0;
	NRF_PWM0->TASKS_STOP = 1;
	k_sleep(K_MSEC(1));
	NRF_PWM0->ENABLE = 0;
	NRF_PWM0->PSEL.OUT[0] = 0xFFFFFFFF; /* back to GPIO, which holds it low */
	nrf_gpio_pin_clear(PIN_READER_POWER);
	nrf_gpio_pin_set(PIN_FIELD_LED);
	/* Let the card lose power, so it starts fresh next time. */
	k_sleep(K_MSEC(30));
}

static size_t put(size_t n, uint16_t value, size_t cycles)
{
	for (size_t i = 0; i < cycles; i++) {
		buf[n++] = value;
	}
	return n;
}

/* Every command must fit the sequence buffer, and have at least one bit. */
static bool send_valid(const uint8_t *cmd, size_t len)
{
	if (len < 6 || cmd[0] == 0 || cmd[1] == 0 || cmd[2] == 0 || cmd[3] == 0) {
		return false;
	}
	size_t per_bit = MAX(cmd[2], cmd[3]) + cmd[1];

	for (size_t i = 4; i < len;) {
		size_t bits = cmd[i];
		size_t bytes = DIV_ROUND_UP(bits, 8);

		if (bits == 0 || i + 1 + bytes > len || cmd[0] + bits * per_bit + 1 > SAMPLES) {
			return false;
		}
		i += 1 + bytes;
	}
	return true;
}

static int do_send(void)
{
	const uint8_t start = job_cmd[0], gap = job_cmd[1], zero = job_cmd[2], one = job_cmd[3];

	field_on();
	for (size_t i = 4; i < job_len;) {
		size_t bits = job_cmd[i++];
		size_t n = put(0, CARRIER_OFF, start);

		for (size_t b = 0; b < bits; b++) {
			bool bit = job_cmd[i + b / 8] & (0x80 >> (b % 8));

			n = put(n, CARRIER_ON, bit ? one : zero);
			n = put(n, CARRIER_OFF, gap);
		}
		n = put(n, CARRIER_ON, 1); /* and stays on */
		i += DIV_ROUND_UP(bits, 8);
		pwm_play(buf, n);
		k_sleep(K_MSEC(PROGRAM_MS));
	}
	field_off();
	return 0;
}

static int record(void)
{
	int err = 0;

	NRF_SAADC->ENABLE = 1;
	for (int i = 0; i < 8; i++) {
		NRF_SAADC->CH[i].PSELP = 0;
		NRF_SAADC->CH[i].PSELN = 0;
	}
	NRF_SAADC->CH[0].PSELP = SIGNAL_AIN;
	/* Gain 1/6 with the 0.6 V reference: 0 to 3.6 V. */
	NRF_SAADC->CH[0].CONFIG =
		(SAADC_CH_CONFIG_GAIN_Gain1_6 << SAADC_CH_CONFIG_GAIN_Pos) |
		(SAADC_CH_CONFIG_REFSEL_Internal << SAADC_CH_CONFIG_REFSEL_Pos) |
		(SAADC_CH_CONFIG_TACQ_5us << SAADC_CH_CONFIG_TACQ_Pos);
	NRF_SAADC->RESOLUTION = SAADC_RESOLUTION_VAL_12bit;
	NRF_SAADC->OVERSAMPLE = 0;
	/* Timer at 16 MHz, from the same clock as the carrier: in step with it. */
	NRF_SAADC->SAMPLERATE = ((LF_SAMPLE_US * 16) << SAADC_SAMPLERATE_CC_Pos) |
				(SAADC_SAMPLERATE_MODE_Timers << SAADC_SAMPLERATE_MODE_Pos);
	NRF_SAADC->INTENCLR = 0xFFFFFFFF;
	NRF_SAADC->RESULT.PTR = (uint32_t)buf;
	NRF_SAADC->RESULT.MAXCNT = SAMPLES;
	NRF_SAADC->EVENTS_STARTED = 0;
	NRF_SAADC->EVENTS_END = 0;
	NRF_SAADC->EVENTS_STOPPED = 0;
	__DSB();
	NRF_SAADC->TASKS_START = 1;
	if (!WAIT_FOR(NRF_SAADC->EVENTS_STARTED, 1000, k_busy_wait(1))) {
		err = -EIO;
	} else {
		NRF_SAADC->TASKS_SAMPLE = 1;
		k_sleep(K_USEC(SAMPLES * LF_SAMPLE_US + 2000));
		if (!NRF_SAADC->EVENTS_END) {
			err = -EIO;
		}
	}
	NRF_SAADC->TASKS_STOP = 1;
	(void)WAIT_FOR(NRF_SAADC->EVENTS_STOPPED, 1000, k_busy_wait(1));
	NRF_SAADC->CH[0].PSELP = 0;
	NRF_SAADC->SAMPLERATE = 0;
	NRF_SAADC->ENABLE = 0;
	return err;
}

static int do_read(uint16_t *low, uint16_t *high)
{
	field_on();
	int err = record();

	field_off();
	if (err) {
		return err;
	}

	int lo = INT16_MAX, hi = 0;

	for (size_t i = 0; i < SAMPLES; i++) {
		int v = MAX((int16_t)buf[i], 0);

		buf[i] = v;
		lo = MIN(lo, v);
		hi = MAX(hi, v);
	}
	*low = lo;
	*high = hi;

	/* Scale to 8 bits in place: the bytes never overtake the words. */
	uint8_t *out = (uint8_t *)buf;
	int span = MAX(hi - lo, 1);

	for (size_t i = 0; i < SAMPLES; i++) {
		out[i] = (buf[i] - lo) * 255 / span;
	}

	uint8_t frame[BLE_CLIP_INBOX_MAX];
	size_t chunk = MIN(ble_clip_inbox_mtu(), sizeof(frame)) - 3;

	for (size_t i = 0; i < SAMPLES && !err; i += chunk) {
		size_t n = MIN(chunk, SAMPLES - i);

		frame[0] = FRAME_DATA;
		sys_put_le16(i, &frame[1]);
		memcpy(&frame[3], &out[i], n);
		err = ble_clip_inbox_send(frame, 3 + n);
	}
	return err;
}

static void lf_thread(void *a, void *b, void *c)
{
	ARG_UNUSED(a);
	ARG_UNUSED(b);
	ARG_UNUSED(c);

	for (;;) {
		k_sem_take(&go, K_FOREVER);

		uint16_t low = 0, high = 0;
		int err = job_op == OP_READ ? do_read(&low, &high) : do_send();
		uint8_t op = job_op;
		uint8_t done[9] = { FRAME_DONE, op, (uint8_t)-err };
		size_t len = 3;

		if (op == OP_READ) {
			sys_put_le16(SAMPLES, &done[3]);
			sys_put_le16(low, &done[5]);
			sys_put_le16(high, &done[7]);
			len = 9;
		}
		LOG_INF("op 0x%02x: %d (signal %u-%u)", op, err, low, high);
		/* Before DONE goes out: the phone may answer it with the next op. */
		atomic_set(&busy, 0);
		(void)ble_clip_inbox_send(done, len);
	}
}

K_THREAD_DEFINE(lf_tid, 1536, lf_thread, NULL, NULL, NULL, 8, 0, 0);

int lf_card_read(void)
{
	if (!atomic_cas(&busy, 0, 1)) {
		return -EBUSY;
	}
	job_op = OP_READ;
	k_sem_give(&go);
	return 0;
}

int lf_card_send(const uint8_t *cmd, size_t len)
{
	if (len > sizeof(job_cmd) || !send_valid(cmd, len)) {
		return -EINVAL;
	}
	if (!atomic_cas(&busy, 0, 1)) {
		return -EBUSY;
	}
	memcpy(job_cmd, cmd, len);
	job_len = len;
	job_op = OP_SEND;
	k_sem_give(&go);
	return 0;
}

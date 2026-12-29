package dev.iskorka.shared.net;

import dev.iskorka.shared.audio.Adpcm;
import io.netty.buffer.ByteBuf;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Разговор мода у игрока с модом на сервере. В каждую сторону один канал с байтами, а разбираем их сами: чужая версия или мусор
 * превращаются в null, а не в ошибку соединения. Сообщения {@link #HELLO} и {@link #WELCOME} начинаются с номера версии всегда.
 */
public final class Wire {
	public static final int PROTOCOL = 1;
	/** Самое длинное, что клиент вправе прислать: кусок звука. */
	public static final int MAX_UP = Adpcm.MAX_CHUNK + 16;
	private static final int MAX_DOWN = 8192;

	// игрок → сервер
	public static final byte HELLO = 1, PRESS = 2, SOUND = 3, RELEASE = 4;
	// сервер → игрок
	public static final byte WELCOME = 1, STATE = 2, HEARD = 3, VOICE = 4, HUSH = 5, NOTICE = 6;

	public record Up(byte[] data) implements CustomPacketPayload {
		public static final Type<Up> TYPE = new Type<>(Identifier.fromNamespaceAndPath("iskorka-server", "up"));

		@Override
		public Type<Up> type() {
			return TYPE;
		}
	}

	public record Down(byte[] data) implements CustomPacketPayload {
		public static final Type<Down> TYPE = new Type<>(Identifier.fromNamespaceAndPath("iskorka-server", "down"));

		@Override
		public Type<Down> type() {
			return TYPE;
		}
	}

	private Wire() {}

	public static void register() {
		PayloadTypeRegistry.serverboundPlay().register(Up.TYPE, bytes(Up::data, Up::new, MAX_UP));
		PayloadTypeRegistry.clientboundPlay().register(Down.TYPE, bytes(Down::data, Down::new, MAX_DOWN));
	}

	/** Слишком длинное дочитывается и становится пустым: соединение от этого не рвётся. */
	private static <T extends CustomPacketPayload> StreamCodec<ByteBuf, T> bytes(java.util.function.Function<T, byte[]> get, java.util.function.Function<byte[], T> make, int max) {
		return StreamCodec.of((buf, p) -> buf.writeBytes(get.apply(p)), buf -> {
			int n = buf.readableBytes();
			byte[] data = new byte[n > max ? 0 : n];
			if (n > max) buf.skipBytes(n);
			else buf.readBytes(data);
			return make.apply(data);
		});
	}

	public interface Writer {
		void write(DataOutputStream out) throws IOException;
	}

	public interface Reader<T> {
		T read(DataInputStream in) throws IOException;
	}

	public static byte[] write(byte kind, Writer body) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (DataOutputStream d = new DataOutputStream(out)) {
			d.writeByte(kind);
			body.write(d);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	/** @return null, если сообщение не разобрать. */
	public static <T> T read(byte[] data, Reader<T> body) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			in.readByte();
			return body.read(in);
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}
}

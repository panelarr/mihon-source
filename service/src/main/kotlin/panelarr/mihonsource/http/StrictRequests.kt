// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.http

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.util.JsonFormat
import com.linecorp.armeria.common.grpc.GrpcJsonMarshaller
import io.grpc.MethodDescriptor
import io.grpc.ServiceDescriptor
import io.grpc.Status
import panelarr.mihon.v1.SetBrowserRequest
import java.io.InputStream

/**
 * JSON requests ignore unknown fields, so that a newer client still works. Where a request
 * that reads as empty undoes a setting, as SetBrowser's does, a misspelt field has to be
 * refused instead.
 */
internal class StrictRequests(
    private val lenient: GrpcJsonMarshaller,
) : GrpcJsonMarshaller by lenient {
    override fun <T : Any> deserializeMessage(
        marshaller: MethodDescriptor.Marshaller<T>,
        inputStream: InputStream,
    ): T {
        val prototype = (marshaller as? MethodDescriptor.PrototypeMarshaller<T>)?.messagePrototype
        if (prototype !is SetBrowserRequest) return lenient.deserializeMessage(marshaller, inputStream)
        val request = SetBrowserRequest.newBuilder()
        try {
            JsonFormat.parser().merge(inputStream.reader(), request)
        } catch (
            @Suppress("SwallowedException") e: InvalidProtocolBufferException,
        ) {
            // Its message quotes the request, which may hold a secret.
            throw Status.INVALID_ARGUMENT
                .withDescription("the request isn't valid, or has a field SetBrowser doesn't take")
                .asRuntimeException()
        }
        @Suppress("UNCHECKED_CAST")
        return request.build() as T
    }

    companion object {
        fun factory(service: ServiceDescriptor): GrpcJsonMarshaller = StrictRequests(GrpcJsonMarshaller.of(service))
    }
}

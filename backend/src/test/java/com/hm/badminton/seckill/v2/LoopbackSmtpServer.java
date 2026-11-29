package com.hm.badminton.seckill.v2;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;

/** Disposable SMTP peer: never relays mail or resolves any recipient domain. */
final class LoopbackSmtpServer implements AutoCloseable {
    enum Mode { ACCEPT, REJECT_451, REJECT_550, ACCEPT_THEN_DISCONNECT }
    private final ServerSocket server;
    private final ExecutorService workers=Executors.newCachedThreadPool();
    final List<String> accepted=new CopyOnWriteArrayList<>();
    volatile Mode mode=Mode.ACCEPT;
    LoopbackSmtpServer() throws IOException {
        server=new ServerSocket(0,50,InetAddress.getByName("127.0.0.1"));
        workers.submit(()->{while(!server.isClosed())try{Socket socket=server.accept();workers.submit(()->serve(socket));}
            catch(IOException e){if(!server.isClosed())throw new UncheckedIOException(e);}});
    }
    int port(){return server.getLocalPort();}
    private void serve(Socket socket){
        try(socket;var in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8));
            var out=new PrintWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.UTF_8),true)){
            socket.setSoTimeout(15000);reply(out,"220 loopback-test ESMTP");
            String line;boolean data=false;StringBuilder content=new StringBuilder();Mode selected=mode;
            while((line=in.readLine())!=null){
                if(data){if(!line.equals(".")){content.append(line).append('\n');continue;}
                    accepted.add(content.toString());data=false;
                    if(selected==Mode.ACCEPT_THEN_DISCONNECT)return;
                    reply(out,"250 accepted locally only");continue;}
                if(line.startsWith("EHLO")||line.startsWith("HELO"))reply(out,"250 loopback-test");
                else if(line.startsWith("MAIL FROM"))reply(out,"250 sender ok");
                else if(line.startsWith("RCPT TO"))reply(out,selected==Mode.REJECT_451?"451 test transient":selected==Mode.REJECT_550?"550 test rejected":"250 recipient ok");
                else if(line.equals("DATA")){data=true;reply(out,"354 end with dot");}
                else if(line.equals("QUIT")){reply(out,"221 bye");return;}
                else reply(out,"250 ok");
            }
        }catch(IOException ignored){/* Test transport disconnect is an explicit scenario. */}
    }
    private static void reply(PrintWriter out,String text){out.print(text+"\r\n");out.flush();}
    @Override public void close() throws IOException {server.close();workers.shutdownNow();}
}

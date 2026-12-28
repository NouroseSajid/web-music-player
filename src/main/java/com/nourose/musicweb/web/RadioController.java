package com.nourose.musicweb.web;

import com.nourose.musicweb.service.RadioStreamService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.io.IOException;

/** Continuous MP3 stream mixing the current song and the ready queue. */
@Controller
public class RadioController {

    private final RadioStreamService radio;

    public RadioController(RadioStreamService radio) {
        this.radio = radio;
    }

    @RequestMapping(value = "/api/radio", method = {RequestMethod.GET, RequestMethod.HEAD})
    public void radio(HttpServletRequest request, HttpServletResponse response) throws IOException {
        radio.stream(request, response);
    }
}
